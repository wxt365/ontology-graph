package org.ontograph.observability;

import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionObservationTest {
    @TempDir
    Path state;
    private static final String CYPHER = "MATCH (n:person {name:$secret}) RETURN n.name";
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private final DataSource pool = mock(DataSource.class);
    private final Connection db = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final QueryMetrics metrics = new QueryMetrics(registry, 0);

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    private GraphService service() throws Exception {
        return GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, metrics);
    }

    private GraphService.PublishedSchema published() throws Exception {
        return new GraphService.PublishedSchema(9, Schema.load(Path.of("examples/modern/schema.json")), "secret-graph");
    }

    private void jdbc() throws Exception {
        when(pool.getConnection()).thenReturn(db);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        var rows = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn("private-value");
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private void clear() {
        assertEquals(0, gauge("ontograph.query.inflight"));
        assertEquals(0, gauge("ontograph.doris.statements.active"));
        assertEquals(0, gauge("ontograph.doris.cancellations.active"));
        assertTrue(metrics.activeQueries().queries().isEmpty());
        for (var stage : QueryObservation.Stage.values())
            assertEquals(0, registry.get("ontograph.query.stage.active").tag("stage", QueryObservation.label(stage)).gauge().value());
    }

    @Test
    void phases_knownJdbcDelaysAndClose_recordSeparateTimesAndKeepStablePrivateSummary() throws Exception {
        jdbc();
        var service = service();
        var published = published();
        var ids = new ArrayList<String>();
        when(pool.getConnection()).thenAnswer(invocation -> {
            var active = metrics.activeQueries().queries().getFirst();
            ids.add(active.requestId());
            assertEquals("acquire", active.stage());
            assertEquals("sql", active.mode());
            assertEquals(0, active.sqlAttempts());
            String body = new ObjectMapper().writeValueAsString(active);
            for (String secret : List.of("secret-graph", "private-value", "MATCH", "jdbc:mysql", "parameters"))
                assertFalse(body.contains(secret));
            clock.add(Duration.ofMillis(20));
            return db;
        });
        var rows = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(statement.executeQuery()).thenAnswer(invocation -> {
            var active = metrics.activeQueries().queries().getFirst();
            assertEquals(ids.getFirst(), active.requestId());
            assertEquals("execute", active.stage());
            assertTrue(active.jdbcActive());
            assertEquals(1, active.sqlExecutions());
            clock.add(Duration.ofMillis(30));
            return rows;
        });
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenAnswer(invocation -> {
            clock.add(Duration.ofMillis(5));
            return "private-value";
        });
        doAnswer(invocation -> {
            clock.add(Duration.ofMillis(2));
            return null;
        }).when(rows).close();
        doAnswer(invocation -> {
            clock.add(Duration.ofMillis(3));
            return null;
        }).when(statement).close();
        doAnswer(invocation -> {
            assertEquals("release", metrics.activeQueries().queries().getFirst().stage());
            clock.add(Duration.ofMillis(7));
            return null;
        }).when(db).close();
        assertEquals(List.of(List.of("private-value")), service.query(published, CYPHER, Map.of("secret", "private-value")).rows());
        for (var stage : Map.of("acquire", 20, "execute", 40, "release", 7).entrySet())
            assertEquals(stage.getValue().doubleValue(), registry.get("ontograph.query.stage.duration").tags("stage", stage.getKey(), "outcome", "success").timer().totalTime(TimeUnit.MILLISECONDS));
        assertEquals(67, registry.get("ontograph.query.execution.duration").tags("mode", "sql", "outcome", "success").timer().totalTime(TimeUnit.MILLISECONDS));
        assertEquals(40, registry.get("ontograph.doris.statement.duration").tag("outcome", "success").timer().totalTime(TimeUnit.MILLISECONDS));
        assertEquals(1, registry.get("ontograph.doris.rows").counter().count());
        clear();
    }

    @Test
    void prepareFailure_countsAttemptWithoutPretendingExecuteWasSentAndClosesConnection() throws Exception {
        jdbc();
        when(db.prepareStatement(anyString())).thenThrow(new SQLException("private prepare"));
        assertThrows(SQLException.class, () -> service().query(published(), CYPHER, Map.of("secret", "v")));
        assertEquals(0, registry.get("ontograph.doris.executions").counter().count());
        assertEquals(1, registry.get("ontograph.doris.statement.duration").tag("outcome", "error").timer().count());
        verify(db).close();
        clear();
    }

    @Test
    void executeAndCloseFailure_preservesPrimaryAndSuppressedExceptionsAndFailedStage() throws Exception {
        jdbc();
        var primary = new SQLException("execute");
        var close = new SQLException("close");
        when(statement.executeQuery()).thenThrow(primary);
        doThrow(close).when(db).close();
        var error = assertThrows(SQLException.class, () -> service().query(published(), CYPHER, Map.of("secret", "v")));
        assertSame(primary, error);
        assertTrue(Arrays.asList(error.getSuppressed()).contains(close));
        assertEquals(1, registry.get("ontograph.query.stage.duration").tags("stage", "release", "outcome", "error").timer().count());
        assertEquals(1, registry.get("ontograph.query.execution.duration").tags("mode", "sql", "outcome", "doris_error").timer().count());
        clear();
    }

    @Test
    void cancellation_failureAndRepeatedSignals_recordOnceAndReleaseAllObservationResources() throws Exception {
        jdbc();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var token = new QueryCancellation();
        when(statement.executeQuery()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试等待超时");
            throw new SQLException("被取消");
        });
        doAnswer(invocation -> {
            cancelled.countDown();
            throw new SQLException("private cancel failure");
        }).when(statement).cancel();
        var service = service();
        var published = published();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var pending = executor.submit(() -> service.query(published, CYPHER, Map.of("secret", "private-value"), token));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                token.cancel();
                token.cancel();
                assertTrue(metrics.activeQueries().queries().getFirst().cancelled());
                assertTrue(cancelled.await(5, TimeUnit.SECONDS));
                release.countDown();
                assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS)).getCause());
                assertEquals(1, registry.get("ontograph.doris.cancellations.requested").counter().count());
                assertEquals(1, registry.get("ontograph.doris.cancellation.duration").tag("outcome", "error").timer().count());
                assertEquals(1, registry.get("ontograph.doris.cancellations.attempts").counter().count());
                assertSame(QueryObservation.NONE, token.observation());
                clear();
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void diagnosticCapacity_isBoundedAndReleasedForLaterQueries() throws Exception {
        var observations = new CopyOnWriteArrayList<QueryObservation>();
        try (var executor = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 140; i++)
                tasks.add(() -> {
                    observations.add(metrics.observe(1, "private"));
                    return null;
                });
            for (var result : executor.invokeAll(tasks)) result.get();
        }
        var active = metrics.activeQueries();
        assertEquals(140, active.total());
        assertEquals(128, active.tracked());
        assertTrue(active.truncated());
        observations.forEach(observation -> metrics.finish(observation, QueryMetrics.Outcome.INVALID, null, "private"));
        clear();
        var next = metrics.observe(2, "private");
        assertEquals(1, metrics.activeQueries().tracked());
        metrics.finish(next, QueryMetrics.Outcome.SUCCESS, null, "private");
        metrics.finish(next, QueryMetrics.Outcome.SUCCESS, null, "private");
        clear();
    }

    @Test
    void cancellationContext_alreadyInUse_doesNotReplaceExistingObservation() throws Exception {
        var first = metrics.observe(1, "private");
        var token = new QueryCancellation();
        try (var registration = token.observe(first)) {
            assertThrows(IllegalStateException.class, () -> service().query(published(), CYPHER, Map.of("secret", "v"), token));
            assertSame(first, token.observation());
            assertEquals(1, metrics.activeQueries().total());
            verifyNoInteractions(pool);
        } finally {
            metrics.finish(first, QueryMetrics.Outcome.SUCCESS, null, "private");
        }
        clear();
    }

    @Test
    void cancellation_schedulerFailure_completesWaitAndRetainsFailureInsteadOfHangingClose() throws Exception {
        jdbc();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var token = org.ontograph.executor.CancellationFixtures.withThreads(task -> {
            throw new IllegalStateException("无法创建测试线程");
        });
        when(statement.executeQuery()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试等待超时");
            throw new SQLException("执行结束");
        });
        var service = service();
        var published = published();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var pending = executor.submit(() -> service.query(published, CYPHER, Map.of("secret", "v"), token));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, token::cancel);
                release.countDown();
                var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS)).getCause();
                assertInstanceOf(QueryCancellation.Cancelled.class, failure);
                assertTrue(Arrays.stream(failure.getSuppressed()).anyMatch(error -> error.getCause() instanceof IllegalStateException));
                assertEquals(1, registry.get("ontograph.doris.cancellation.duration").tag("outcome", "error").timer().count());
                verify(statement, never()).cancel();
                clear();
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }
}
