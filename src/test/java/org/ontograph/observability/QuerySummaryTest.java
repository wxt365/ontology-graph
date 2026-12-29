package org.ontograph.observability;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuerySummaryTest {
    @TempDir
    Path state;
    final MockClock clock = new MockClock();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    final QueryMetrics metrics = new QueryMetrics(meters, 0);
    final DataSource pool = mock(DataSource.class);
    final Connection db = mock(Connection.class);
    final PreparedStatement stmt = mock(PreparedStatement.class);
    final String id = "00000000-0000-4000-8000-000000000001", path = "/graphs/example/query";
    final Schema schema = new Schema(Map.of("V", GraphFixtures.mapping("private_table", "id", null, null, null, null, Map.of("name", "private_column"))), Map.of());

    GraphService service() throws Exception {
        return GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, metrics);
    }

    GraphService.PublishedSchema published() {
        return new GraphService.PublishedSchema(7, schema, "example");
    }

    HttpExecutions registry() {
        var r = new HttpExecutions(8, 30000, 120000);
        r.reserve("example", id, "owner", path);
        return r;
    }

    void jdbc() throws Exception {
        when(pool.getConnection()).thenAnswer(i -> {
            clock.add(Duration.ofMillis(20));
            return db;
        });
        when(db.prepareStatement(anyString())).thenReturn(stmt);
        var rows = mock(ResultSet.class);
        var meta = mock(ResultSetMetaData.class);
        when(stmt.executeQuery()).thenAnswer(i -> {
            clock.add(Duration.ofMillis(30));
            return rows;
        });
        when(rows.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn("private-value");
        doAnswer(i -> {
            clock.add(Duration.ofMillis(7));
            return null;
        }).when(db).close();
    }

    @Test
    void success_freezesPrivateSummaryAndSharesOwnerRetentionWithoutRequery() throws Exception {
        jdbc();
        var r = registry();
        var service = service();
        r.run("example", id, "owner", path, c -> service.query(published(), "MATCH (n:V {name:$private}) RETURN n.name", Map.of("private", "private-value"), c));
        var summary = r.summary("example", id, "owner");
        var q = summary.query();
        assertEquals(HttpExecutions.State.SUCCEEDED, summary.execution().state());
        assertEquals(7, q.schemaVersion());
        assertEquals("sql", q.mode());
        assertEquals("FIXED_UP_TO_THREE_SEGMENTS", q.reason());
        assertEquals(20, q.stageMs().get("acquire"));
        assertEquals(30, q.stageMs().get("execute"));
        assertEquals(7, q.stageMs().get("release"));
        assertEquals(1, q.sqlAttempts());
        assertEquals(1, q.sqlExecutions());
        assertEquals(1, q.jdbcRows());
        assertEquals(1, q.returnedRows());
        assertEquals(false, q.resultTruncated());
        assertNull(q.dorisScannedRows());
        assertEquals(0, q.profiledStatements());
        clock.add(Duration.ofSeconds(30));
        assertEquals(q, r.summary("example", id, "owner").query());
        verify(stmt, times(1)).executeQuery();
        for (String secret : List.of("private-value", "private_table", "private_column", "MATCH", "parameters", "jdbc:mysql"))
            assertFalse(new ObjectMapper().writeValueAsString(summary).contains(secret), secret);
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> r.summary("example", id, "other")).status());
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> r.summary("other", id, "owner")).status());
        assertThrows(UnsupportedOperationException.class, () -> q.stageMs().put("fake", 1L));
    }

    @Test
    void compileAndPrepareFailures_keepActualCountersAndNeverCopyExceptionText() throws Exception {
        jdbc();
        var service = service();
        var r = registry();
        assertThrows(IllegalArgumentException.class, () -> r.run("example", id, "owner", path, c -> service.query(published(), "CREATE (n)", Map.of(), c)));
        var q = r.summary("example", id, "owner").query();
        assertEquals("unknown", q.mode());
        assertEquals("NOT_SELECTED", q.reason());
        assertEquals("compile", q.failure().stage());
        assertEquals(0, q.sqlAttempts());
        verifyNoInteractions(pool);
        var next = registry();
        when(db.prepareStatement(anyString())).thenThrow(new SQLException("sensitive sql/private_table"));
        assertThrows(SQLException.class, () -> next.run("example", id, "owner", path, c -> service.query(published(), "MATCH (n:V) RETURN n.name", Map.of(), c)));
        q = next.summary("example", id, "owner").query();
        assertEquals(1, q.sqlAttempts());
        assertEquals(0, q.sqlExecutions());
        assertEquals(0, q.jdbcRows());
        assertEquals("execute", q.failure().stage());
        assertFalse(q.toString().contains("sensitive"));
        assertEquals(0, metrics.activeQueries().total());
    }

    @Test
    void preliminaryMetadata_countsActualSqlAndRowsBeforeEngineObservation() throws Exception {
        jdbc();
        var r = registry();
        var service = service();
        var metadata = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(db.prepareStatement(startsWith("SELECT COLUMN_NAME"))).thenReturn(metadata);
        when(metadata.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("id", "private_column");
        when(rows.getString(2)).thenReturn("bigint", "varchar(128)");
        r.run("example", id, "owner", path, c -> {
            MappingStore.validateColumns(schema, db, new HashMap<>(), Long.MAX_VALUE, c);
            return service.query(published(), "MATCH (n:V) RETURN n.name", Map.of(), c);
        });
        var q = r.summary("example", id, "owner").query();
        assertEquals(2, q.sqlAttempts());
        assertEquals(2, q.sqlExecutions());
        assertEquals(3, q.jdbcRows());
        assertEquals(1, meters.get("ontograph.doris.executions").counter().count(), "原聚合指标只覆盖执行服务，前置计数仅属于本次诊断");
    }

    @Test
    void layers_configuredRetention_changesOnlyDetailsAndKeepsOmittedCount() {
        for (int maximum : List.of(0, 2, 200)) {
            var configured = new QueryMetrics(meters, 0, new QueryDiagnosticLimits(maximum));
            var context = new QueryCancellation();
            var observation = configured.observe(1, "private");
            observation.enableDetails(context);
            for (int index = 0; index < 201; index++)
                try (var layer = observation.layer(0, index, 1, false)) {
                    layer.success();
                }
            var summary = observation.summary(null, null);
            assertEquals(maximum, summary.layers().size());
            assertEquals(201 - maximum, summary.omittedLayers());
            configured.finish(observation, QueryMetrics.Outcome.SUCCESS, null, "private");
        }
        assertThrows(IllegalArgumentException.class, () -> new QueryDiagnosticLimits(-1));
    }

    @Test
    void layers_areBoundedFreezeFailuresAndIncludePartialJdbcReads() throws Exception {
        var r = registry();
        assertThrows(Query.TraversalLimit.class, () -> r.run("example", id, "owner", path, c -> {
            var obs = metrics.observe(7, "private");
            try (var attached = c.observe(obs)) {
                obs.mode(new Compiler.Plan("not retained", List.of()));
                try (var phase = obs.phase(QueryObservation.Stage.EXECUTE)) {
                    for (int i = 1; i <= 129; i++)
                        try (var layer = obs.layer(0, i, 1, false)) {
                            layer.success();
                        }
                    try (var layer = obs.layer(1, 1, 2, false); var call = c.statement()) {
                        call.executing();
                        call.row();
                        call.row();
                        throw new Query.TraversalLimit("do not copy private message", new QuerySummary.Limit("FRONTIER", 1, 2L));
                    }
                }
            } catch (Query.TraversalLimit error) {
                obs.failed(error, QueryMetrics.Outcome.TRAVERSAL_LIMIT);
                throw error;
            } finally {
                metrics.finish(obs, QueryMetrics.Outcome.TRAVERSAL_LIMIT, null, "private");
                c.completeSummary(obs, QueryMetrics.Outcome.TRAVERSAL_LIMIT, null);
            }
        }));
        var q = r.summary("example", id, "owner").query();
        assertEquals(128, q.layers().size());
        assertEquals(2, q.omittedLayers());
        assertEquals(130, q.failure().layer());
        assertEquals("execute", q.failure().stage());
        assertEquals("FRONTIER", q.failure().limit().constraint());
        assertEquals(2, q.jdbcRows());
        assertEquals(1, q.sqlExecutions());
        assertFalse(q.toString().contains("private message"));
        assertEquals(2, q.work().get("adjacency_jdbc_rows"));
        assertEquals(1, q.work().get("adjacency_sql_calls"));
    }

    @Test
    void metadataFailureBeforePlan_hasUnknownModeWithRealWorkAndNoPayload() throws Exception {
        var r = registry();
        assertThrows(IllegalArgumentException.class, () -> r.run("example", id, "owner", path, c -> {
            try (var call = c.statement()) {
                call.executing();
                call.row();
                call.success();
            }
            throw new IllegalArgumentException("secret schema details");
        }));
        var q = r.summary("example", id, "owner").query();
        assertEquals("unknown", q.mode());
        assertEquals("preparation", q.failure().stage());
        assertEquals(1, q.jdbcRows());
        assertEquals(1, q.sqlExecutions());
        assertFalse(q.toString().contains("secret"));
    }

    @Test
    void reservedAndExpiredSummary_neverPretendsSqlWasExecuted_andExpiresWithLedger() throws Exception {
        var clock = new AtomicLong();
        var r = org.ontograph.api.execution.ExecutionFixtures.withClock(1, 100, 1000, clock::get);
        r.reserve("example", id, "owner", path);
        assertNull(r.summary("example", id, "owner").query());
        clock.set(100_000_000);
        assertEquals(HttpExecutions.State.EXPIRED, r.summary("example", id, "owner").execution().state());
        clock.addAndGet(1_000_000_000);
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> r.summary("example", id, "owner")).status());
    }

    @Test
    void untrackedQuery_doesNotRetainDiagnostics() throws Exception {
        jdbc();
        var token = new QueryCancellation();
        service().query(published(), "MATCH (n:V) RETURN n.name", Map.of(), token);
        assertNull(token.summary());
        assertEquals(0, metrics.activeQueries().total());
    }

    @Test
    void timeout_doesNotInventLocalBudgetFromUnknownDorisTimeout() throws Exception {
        jdbc();
        var service = service();
        for (boolean local : List.of(false, true)) {
            var r = registry();
            doThrow(local ? new Query.ExecutionTimeout("private", 1234) : new SQLTimeoutException("private source limit")).when(stmt).executeQuery();
            assertThrows(SQLTimeoutException.class, () -> r.run("example", id, "owner", path, c -> service.query(published(), "MATCH (n:V) RETURN n.name", Map.of(), c)));
            var q = r.summary("example", id, "owner").query();
            assertEquals("timeout", q.failure().code());
            if (local) {
                assertEquals("EXECUTION_TIMEOUT_MS", q.failure().limit().constraint());
                assertEquals(1234, q.failure().limit().maximum());
            } else assertNull(q.failure().limit(), "不能把源端超时推测成命中了本地配置值");
            assertFalse(q.toString().contains("private"));
        }
    }
}
