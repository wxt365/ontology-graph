package org.ontograph.observability;

import java.sql.*;
import java.time.Duration;
import java.util.List;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 逐条SQL诊断必须保持原执行/读取/关闭行为，不额外查询QueryId或泄漏业务内容。 */
class QueryStatementDiagnosticsTest {
    final MockClock clock = new MockClock();
    final QueryMetrics metrics = new QueryMetrics(new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock), 0,
            new QueryDiagnosticLimits(128, 128, true));
    final QueryCancellation context = new QueryCancellation();
    final Connection db = mock(Connection.class);
    final PreparedStatement statement = mock(PreparedStatement.class);
    final ResultSet rows = mock(ResultSet.class);
    final Compiler.Plan plan = new Compiler.Plan("SELECT private_column FROM private_table WHERE id=?", List.of("private-value"));

    void jdbc() throws Exception {
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(call -> {
            clock.add(Duration.ofMillis(20));
            return rows;
        });
        var metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn("private-result");
    }

    @Test
    void tracked_statement_correlatesLayerAndSourceWithoutExtraSqlOrBudgetChange() throws Exception {
        jdbc();
        context.enableDiagnostics();
        var observation = metrics.observe(1, "private-cypher");
        try (var registration = context.observe(observation); var layer = observation.layer(0, 1, 2, true)) {
            assertEquals(List.of(List.of("private-result")), Query.execute(db, plan, 5, context));
            var summary = observation.summary(null, null);
            var detail = summary.statements().getFirst();
            assertEquals(1, detail.sequence());
            assertEquals(1L, detail.layer());
            assertEquals(20, detail.elapsedMs());
            assertEquals(1, detail.jdbcRows());
            assertEquals(5, detail.timeoutSeconds());
            assertTrue(detail.executed());
            assertTrue(detail.sourceCorrelated());
            assertTrue(detail.success());
            assertNull(detail.failureCode());
            assertEquals(observation.requestId(), summary.requestId());
            verify(db).prepareStatement("/*ontograph:" + summary.requestId() + ":1*/ " + plan.sql());
            for (String secret : List.of("SELECT private_column", "private_table", "private_column", "private-value", "private-result", "private-cypher"))
                assertFalse(summary.toString().contains(secret));
        }
        verify(statement).setQueryTimeout(5);
        verify(statement).executeQuery();
        verify(statement).setObject(1, "private-value");
        verify(rows).close();
        verify(statement).close();
        verify(db, never()).createStatement();
        verify(db, never()).close();
    }

    @Test
    void failed_partialRead_recordsRealRowsAndTimeout_withoutReplacingException() throws Exception {
        jdbc();
        var failure = new SQLTimeoutException("private-error");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        context.enableDiagnostics();
        var observation = metrics.observe(1, "private");
        try (var registration = context.observe(observation)) {
            assertSame(failure, assertThrows(SQLException.class, () -> Query.execute(db, plan, 1, context)));
            var detail = observation.summary(null, null).statements().getFirst();
            assertEquals("timeout", detail.failureCode());
            assertFalse(detail.success());
            assertTrue(detail.executed());
            assertEquals(1, detail.jdbcRows());
            assertFalse(detail.toString().contains("private-error"));
        }
        verify(statement).executeQuery();
    }

    @Test
    void prepare_failure_isAttemptedButNotExecuted() throws Exception {
        context.enableDiagnostics();
        var observation = metrics.observe(1, "private");
        when(db.prepareStatement(anyString())).thenThrow(new SQLException("private-error"));
        try (var registration = context.observe(observation)) {
            assertThrows(SQLException.class, () -> Query.execute(db, plan, 5, context));
            var detail = observation.summary(null, null).statements().getFirst();
            assertFalse(detail.executed());
            assertFalse(detail.success());
            assertEquals("doris_error", detail.failureCode());
            assertEquals(5, detail.timeoutSeconds());
        }
    }

    @Test
    void untracked_query_keepsOriginalSqlAndDoesNotRetainStatements() throws Exception {
        jdbc();
        var observation = metrics.observe(1, "private");
        try (var registration = context.observe(observation)) {
            Query.execute(db, plan, 5, context);
            assertNull(context.summary());
        }
        verify(db).prepareStatement(plan.sql());
        verify(statement).executeQuery();
    }

    @Test
    void tracked_defaultConfiguration_retainsTimingButNeverChangesSql() throws Exception {
        jdbc();
        var configured = new QueryMetrics(new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock), 0);
        context.enableDiagnostics();
        var observation = configured.observe(1, "private");
        try (var registration = context.observe(observation)) {
            Query.execute(db, plan, 5, context);
            var detail = observation.summary(null, null).statements().getFirst();
            assertEquals(20, detail.elapsedMs());
            assertFalse(detail.sourceCorrelated());
        }
        verify(db).prepareStatement(plan.sql());
    }

    @Test
    void configuredBound_keepsCountersAndFrozenSnapshotWhileOmittingDetails() throws Exception {
        for (int maximum : List.of(0, 2)) {
            var configured = new QueryMetrics(new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock), 0,
                    new QueryDiagnosticLimits(128, maximum));
            var current = new QueryCancellation();
            current.enableDiagnostics();
            var observation = configured.observe(1, "private");
            try (var registration = current.observe(observation)) {
                for (int i = 0; i < 3; i++)
                    try (var call = current.statement()) {
                        call.executing();
                        call.success();
                    }
                var summary = observation.summary(null, null);
                assertEquals(maximum, summary.statements().size());
                assertEquals(3 - maximum, summary.omittedStatements());
                assertEquals(3, summary.sqlExecutions());
                try (var call = current.statement()) {
                    call.executing();
                }
                assertEquals(maximum, summary.statements().size());
                assertThrows(UnsupportedOperationException.class, () -> summary.statements().clear());
            }
        }
        assertThrows(IllegalArgumentException.class, () -> new QueryDiagnosticLimits(128, -1));
    }
}
