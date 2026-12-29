package org.ontograph.observability;

import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QueryMetricsTest {
    @TempDir
    Path state;

    @Test
    void query_successAndFailures_recordOnceAndReleaseInflight() throws Exception {
        var clock = new MockClock();
        var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            var pool = mock(DataSource.class);
            var service = GraphServiceFixture.create(new com.fasterxml.jackson.databind.ObjectMapper(), state, pool, 1,
                    new QueryMetrics(registry, 0));
            var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
            var failures = new LinkedHashMap<String, Throwable>();
            failures.put("doris_error", new SQLException("不应记录此消息"));
            failures.put("timeout", new SQLTimeoutException());
            failures.put("cancelled", new QueryCancellation.Cancelled());
            failures.put("result_limit", new Query.ResultLimit("超限"));
            failures.put("traversal_limit", new Query.TraversalLimit(1));
            failures.put("error", new IllegalStateException());
            for (var entry : failures.entrySet()) {
                doAnswer(invocation -> {
                    assertEquals(1, registry.get("ontograph.query.inflight").gauge().value());
                    clock.add(Duration.ofMillis(25));
                    throw entry.getValue();
                }).when(pool).getConnection();
                assertThrows(entry.getValue().getClass(), () -> service.query(schema, "MATCH (n:person) RETURN n.name", Map.of()));
                var timer = registry.get("ontograph.query.duration").tag("outcome", entry.getKey()).timer();
                assertEquals(1, timer.count());
                assertEquals(25, timer.totalTime(TimeUnit.MILLISECONDS));
                assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
            }
            assertThrows(IllegalArgumentException.class, () -> service.query(schema, "CREATE (n)", Map.of()));
            assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "invalid").timer().count());
            // 失败后再次进入并成功执行，确认没有泄漏查询额度或活动计数。
            var db = mock(Connection.class);
            var statement = mock(PreparedStatement.class);
            var rows = mock(ResultSet.class);
            var meta = mock(ResultSetMetaData.class);
            doReturn(db).when(pool).getConnection();
            when(db.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(1);
            when(rows.next()).thenReturn(true, false);
            when(rows.getObject(1)).thenReturn("marko");
            assertEquals(List.of(List.of("marko")), service.query(schema, "MATCH (n:person) RETURN n.name", Map.of()).rows());
            assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "success").timer().count());
            assertEquals(1, registry.get("ontograph.query.rows").counter().count());
            assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
            verify(db).close();
            verify(statement).close();
        } finally {
            registry.close();
        }
    }

    @Test
    void query_cancellationWithTimeout_countsCancellationFirst() throws Exception {
        var registry = new SimpleMeterRegistry();
        try {
            var pool = mock(DataSource.class);
            var token = new QueryCancellation();
            when(pool.getConnection()).thenAnswer(invocation -> {
                token.cancel();
                throw new SQLTimeoutException();
            });
            var service = GraphServiceFixture.create(new com.fasterxml.jackson.databind.ObjectMapper(), state, pool, 1,
                    new QueryMetrics(registry, 0));
            var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
            assertThrows(SQLTimeoutException.class, () -> service.query(schema, "MATCH (n:person) RETURN n.name", Map.of(), token));
            assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "cancelled").timer().count());
            assertEquals(0, registry.get("ontograph.query.duration").tag("outcome", "timeout").timer().count());
        } finally {
            registry.close();
        }
    }

    @Test
    void jdbc_firstResponseAndDrain_recordOnlyCompletedStatements() {
        var clock = new MockClock();
        var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            var metrics = new QueryMetrics(registry, 0);
            var observation = metrics.observe(1, "MATCH (n) RETURN n");
            for (boolean success : List.of(false, true)) {
                try (var call = observation.statement()) {
                    call.executing();
                    clock.add(Duration.ofMillis(7));
                    call.firstResponse();
                    clock.add(Duration.ofMillis(3));
                    call.drained();
                    if (success) call.success();
                }
            }
            var first = registry.get("ontograph.doris.jdbc.duration").tag("stage", "first").timer();
            var drain = registry.get("ontograph.doris.jdbc.duration").tag("stage", "drain").timer();
            assertEquals(1, first.count());
            assertEquals(7, first.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS));
            assertEquals(3, drain.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS));
            metrics.finish(observation, QueryMetrics.Outcome.ERROR, null, "");
        } finally {
            registry.close();
        }
    }

    @Test
    void slowQuery_recordsFingerprintWithoutRawQueryParametersOrUnboundedTags() {
        var clock = new MockClock();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var logger = (Logger) LoggerFactory.getLogger(QueryMetrics.class);
        logger.addAppender(appender);
        var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            var metrics = new QueryMetrics(registry, 50);
            String secret = "机密客户值-123";
            String query = "MATCH (n:person {name:'" + secret + "'}) RETURN n.name";
            var observation = metrics.observe(7, query);
            try (var phase = observation.phase(QueryObservation.Stage.ACQUIRE)) {
                clock.add(Duration.ofMillis(50));
                phase.success();
            }
            metrics.finish(observation, QueryMetrics.Outcome.SUCCESS,
                    new GraphService.Result(7, List.of("n"), List.of(List.of(secret)), true), query);
            assertEquals(1, registry.get("ontograph.query.truncated").counter().count());
            assertEquals(1, appender.list.size());
            String log = appender.list.getFirst().getFormattedMessage();
            assertTrue(log.contains("schemaVersion=7"));
            assertTrue(log.contains("elapsedMs=50"));
            assertTrue(log.contains("requestId=" + observation.requestId));
            assertTrue(log.contains("stageMs="));
            assertTrue(log.contains("acquire=50"));
            assertTrue(log.matches(".*fingerprint=[0-9a-f]{64} .*"));
            assertFalse(log.contains(secret));
            assertFalse(log.contains("MATCH"));
            for (var meter : registry.getMeters()) {
                var allowed = Map.of("outcome", Set.of("success", "invalid", "busy", "cancelled", "timeout", "result_limit", "traversal_limit", "doris_error", "error"),
                        "mode", Set.of("unknown", "sql", "frontier", "shortest", "reachability", "similarity", "cycle"),
                        "stage", meter.getId().getName().equals("ontograph.doris.jdbc.duration")
                                ? Set.of("borrow", "first", "drain")
                                : meter.getId().getName().startsWith("ontograph.metadata.")
                                ? Set.of("admission", "acquire", "execute", "release")
                                : Set.of("compile", "acquire", "execute", "normalize", "release"),
                        "kind", Set.of("seeds", "states", "layers", "neighbors", "candidates"),
                        "operation", Set.of("publish", "publish_model", "prepare_publication", "rollback",
                                "draft_inspect", "draft_quality", "quality_check", "catalog_tables",
                                "catalog_columns", "publication_review", "source_access"));
                assertTrue(meter.getId().getTags().stream().allMatch(tag -> allowed.containsKey(tag.getKey()) && allowed.get(tag.getKey()).contains(tag.getValue())));
                assertFalse(meter.getId().toString().contains(secret));
            }
        } finally {
            registry.close();
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void slowQuery_disabledThreshold_logsNothingAndRejectsNegativeConfiguration() {
        var clock = new MockClock();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var logger = (Logger) LoggerFactory.getLogger(QueryMetrics.class);
        logger.addAppender(appender);
        var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        try {
            assertThrows(IllegalArgumentException.class, () -> new QueryMetrics(registry, -1));
            var metrics = new QueryMetrics(registry, 0);
            long started = metrics.start();
            clock.add(Duration.ofHours(1));
            metrics.finish(started, QueryMetrics.Outcome.INVALID, null, 0, null);
            assertTrue(appender.list.isEmpty());
        } finally {
            registry.close();
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
