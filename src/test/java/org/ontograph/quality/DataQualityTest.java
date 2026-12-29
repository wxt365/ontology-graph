package org.ontograph.quality;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DataQualityTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private DataQuality.Plan plan(List<DataQuality.Rule> rules, int examples) throws Exception {
        return DataQuality.plan(schema(), new DataQuality.Options(List.of("person"), List.of(), rules, 5000, examples, 128));
    }

    @Test
    void plan_scopeRulesAndBudget_validateBeforeExecution() throws Exception {
        var schema = schema();
        assertEquals(12, DataQuality.plan(schema, new DataQuality.Options(null, null, null, 5000, 5, 128)).checks().size());
        var edgeOnly = DataQuality.plan(schema, new DataQuality.Options(List.of(), List.of("knows", "knows"), null, 5000, 1, 4));
        assertEquals(4, edgeOnly.checks().size());
        assertTrue(edgeOnly.checks().stream().filter(check -> check.rule() == DataQuality.Rule.DANGLING_SOURCE)
                .allMatch(check -> check.query().sql().contains("LEFT ANTI JOIN `internal`.`graph_demo`.`people`")));
        for (var options : List.of(new DataQuality.Options(List.of("missing"), List.of(), null, 5000, 1, 128),
                new DataQuality.Options(List.of(), List.of(), null, 5000, 1, 128),
                new DataQuality.Options(null, null, null, 5000, 1, 1),
                new DataQuality.Options(List.of("person"), List.of(), List.of(DataQuality.Rule.IDENTITY_SUBSET), 5000, 1, 128)))
            assertThrows(IllegalArgumentException.class, () -> DataQuality.plan(schema, options));
        assertThrows(IllegalArgumentException.class, () -> new DataQuality.Options(null, null, List.of(), 5000, 1, 128));
        assertThrows(IllegalArgumentException.class, () -> new DataQuality.Options(null, null, Arrays.asList((DataQuality.Rule) null), 5000, 1, 128));
        assertThrows(IllegalArgumentException.class, () -> new DataQuality.Options(null, null, null, 99, 1, 128));
        assertThrows(IllegalArgumentException.class, () -> new DataQuality.Options(null, null, null, 5000, 21, 128));
    }

    @Test
    void execute_completeCountsAndBoundedExamples_preserveExactIdsAndImmutability() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.DUPLICATE_ID), 1);
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var id = new java.math.BigInteger("9223372036854775808");
        var result = rows(List.of(List.of(2L, 1, id, 2L), List.of(2L, 1, id.add(java.math.BigInteger.ONE), 3L)), 4);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(result);
        var report = plan.execute(db, new QueryCancellation(), System.nanoTime());
        assertTrue(report.complete());
        assertEquals(Boolean.FALSE, report.valid());
        assertEquals(1, report.completedChecks());
        var check = report.checks().getFirst();
        assertEquals(DataQuality.Status.FAILED, check.status());
        assertEquals(DataQuality.Unit.IDS, check.unit());
        assertEquals(2L, check.violations());
        assertTrue(check.examplesTruncated());
        assertEquals(Map.of("id", id.toString(), "occurrences", 2L), check.examples().getFirst());
        assertThrows(UnsupportedOperationException.class, () -> check.examples().getFirst().put("id", "changed"));
        assertThrows(UnsupportedOperationException.class, () -> report.checks().clear());
        verify(statement).close();
        verify(db, never()).close();
    }

    @Test
    void execute_nullIdExample_distinguishesRealNullFromEmptyOuterJoinRow() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID), 1);
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var result = rows(List.of(Arrays.asList(1L, 1, null)), 3);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(result);
        var check = plan.execute(db, new QueryCancellation(), System.nanoTime()).checks().getFirst();
        assertEquals(1, check.examples().size());
        assertTrue(check.examples().getFirst().containsKey("id"));
        assertNull(check.examples().getFirst().get("id"));
        assertFalse(check.examplesTruncated());
        var empty = rows(List.of(Arrays.asList(0L, null, null)), 3);
        when(statement.executeQuery()).thenReturn(empty);
        var passed = plan.execute(db, new QueryCancellation(), System.nanoTime());
        assertEquals(Boolean.TRUE, passed.valid());
        assertTrue(passed.checks().getFirst().examples().isEmpty());
    }

    @Test
    void execute_countOnly_doesNotConfuseOmittedExamplesWithIncompleteCounts() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID), 0);
        assertFalse(plan.checks().getFirst().query().sql().contains("samples"));
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var result = rows(List.of(List.of(3L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(result);
        var report = plan.execute(db, new QueryCancellation(), System.nanoTime());
        assertTrue(report.complete());
        assertEquals(Boolean.FALSE, report.valid());
        assertEquals(3L, report.checks().getFirst().violations());
        assertTrue(report.checks().getFirst().examples().isEmpty());
        assertTrue(report.checks().getFirst().examplesTruncated());
    }

    @Test
    void execute_expiredOrCancelledBeforeStart_doesNotAccessDatabase() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID, DataQuality.Rule.DUPLICATE_ID), 1);
        var db = mock(Connection.class);
        var report = plan.execute(db, new QueryCancellation(), System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(6));
        assertFalse(report.complete());
        assertNull(report.valid());
        assertEquals(0, report.completedChecks());
        assertTrue(report.checks().stream().allMatch(check -> check.status() == DataQuality.Status.NOT_RUN && check.violations() == null));
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> plan.execute(db, cancellation, System.nanoTime()));
        verifyNoInteractions(db);
    }

    @Test
    void execute_sqlTimeoutOrError_keepsUnknownCountsAndSkipsRemainingChecks() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID, DataQuality.Rule.DUPLICATE_ID), 0);
        for (var error : List.of(new SQLTimeoutException("private SQL details"), new SQLException("private SQL details"))) {
            var db = mock(Connection.class);
            var statement = mock(PreparedStatement.class);
            when(db.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeQuery()).thenThrow(error);
            var report = plan.execute(db, new QueryCancellation(), System.nanoTime());
            assertFalse(report.complete());
            assertNull(report.valid());
            assertEquals(0, report.completedChecks());
            var check = report.checks().getFirst();
            assertEquals(error instanceof SQLTimeoutException ? DataQuality.Status.TIMED_OUT : DataQuality.Status.ERROR, check.status());
            assertNull(check.violations());
            assertEquals(DataQuality.Status.NOT_RUN, report.checks().getLast().status());
            assertFalse(report.toString().contains("private SQL details"));
            verify(db, times(1)).prepareStatement(anyString());
            verify(statement).close();
        }
    }

    @Test
    void execute_errorAfterCompletedCheck_retainsPriorEvidence() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID, DataQuality.Rule.DUPLICATE_ID), 0);
        var db = mock(Connection.class);
        var first = mock(PreparedStatement.class);
        var second = mock(PreparedStatement.class);
        var result = rows(List.of(List.of(0L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(first, second);
        when(first.executeQuery()).thenReturn(result);
        when(second.executeQuery()).thenThrow(new SQLException("failure"));
        var report = plan.execute(db, new QueryCancellation(), System.nanoTime());
        assertFalse(report.complete());
        assertNull(report.valid());
        assertEquals(1, report.completedChecks());
        assertEquals(DataQuality.Status.PASSED, report.checks().getFirst().status());
        assertEquals(0L, report.checks().getFirst().violations());
        assertNull(report.checks().getLast().violations());
        verify(first).close();
        verify(second).close();
    }

    @Test
    void execute_cancelDuringSql_propagatesAndClosesResources() throws Exception {
        var plan = plan(List.of(DataQuality.Rule.NULL_ID), 0);
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var cancellation = new QueryCancellation();
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(invocation -> {
            cancellation.cancel();
            throw new SQLException("cancelled");
        });
        assertThrows(QueryCancellation.Cancelled.class, () -> plan.execute(db, cancellation, System.nanoTime()));
        verify(statement).close();
        verify(db, never()).close();
    }

    @Test
    void execute_sqlFinishesAfterBudget_doesNotDeclarePassingReport() throws Exception {
        var options = new DataQuality.Options(List.of("person"), List.of(), List.of(DataQuality.Rule.NULL_ID), 100, 0, 128);
        var plan = DataQuality.plan(schema(), options);
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var result = rows(List.of(List.of(0L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(invocation -> {
            Thread.sleep(150);
            return result;
        });
        var report = plan.execute(db, new QueryCancellation(), System.nanoTime());
        assertFalse(report.complete());
        assertNull(report.valid());
        assertEquals(0, report.completedChecks());
        assertEquals(DataQuality.Status.TIMED_OUT, report.checks().getFirst().status());
        assertNull(report.checks().getFirst().violations());
        verify(statement).close();
    }

    @Test
    void execute_examplesAcrossChecks_shareResponsePayloadBudget() throws Exception {
        var options = new DataQuality.Options(List.of(), List.of("knows"), List.of(DataQuality.Rule.DANGLING_SOURCE, DataQuality.Rule.DANGLING_TARGET), 5000, 20, 128);
        var plan = DataQuality.plan(schema(), options);
        var db = mock(Connection.class);
        var first = mock(PreparedStatement.class);
        var second = mock(PreparedStatement.class);
        String id = "x".repeat(300000);
        var values = new ArrayList<List<Object>>();
        for (int i = 0; i < 20; i++) values.add(List.of(20L, 1, id, "missing", "missing"));
        var firstRows = rows(values, 5);
        var secondRows = rows(values, 5);
        when(db.prepareStatement(anyString())).thenReturn(first, second);
        when(first.executeQuery()).thenReturn(firstRows);
        when(second.executeQuery()).thenReturn(secondRows);
        assertThrows(Query.ResultLimit.class, () -> plan.execute(db, new QueryCancellation(), System.nanoTime()));
        verify(first).close();
        verify(second).close();
    }

    private static ResultSet rows(List<List<Object>> values, int width) throws Exception {
        var result = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(width);
        var iterator = values.iterator();
        var current = new java.util.concurrent.atomic.AtomicReference<List<Object>>();
        when(result.next()).thenAnswer(invocation -> {
            if (!iterator.hasNext()) return false;
            current.set(iterator.next());
            return true;
        });
        when(result.getObject(anyInt())).thenAnswer(invocation -> current.get().get(invocation.<Integer>getArgument(0) - 1));
        return result;
    }
}
