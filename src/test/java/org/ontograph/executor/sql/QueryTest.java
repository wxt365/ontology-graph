package org.ontograph.executor.sql;

import java.sql.*;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QueryTest {
    @Test void budget_configuredBounds_acceptExactSizeAndReportActualOverrun() {
        var policy = new Query.ExecutionLimits(30, 8, 12);
        var budget = new Query.ResultBudget(policy);
        budget.addRow(List.of("abc")); // 2字节行括号、5字节字符串和1字节列分隔预留。
        budget.addRow(List.of());
        budget.addRow(List.of());
        var total = assertThrows(Query.ResultLimit.class, () -> budget.addRow(List.of()));
        assertEquals("RESULT_BYTES", total.limit().constraint());
        assertEquals(12, total.limit().maximum());
        assertEquals(14, total.limit().observed());
        var row = assertThrows(Query.ResultLimit.class,
                () -> new Query.ResultBudget(policy).addRow(List.of("abcd")));
        assertEquals(8, row.limit().maximum());
        assertEquals(9, row.limit().observed());
    }

    @Test void executionLimits_invalidValues_rejectAndLargeValidValuesDoNotWrap() {
        assertThrows(IllegalArgumentException.class, () -> new Query.ExecutionLimits(0, 8, 12));
        assertThrows(IllegalArgumentException.class, () -> new Query.ExecutionLimits(30, 0, 12));
        assertThrows(IllegalArgumentException.class, () -> new Query.ExecutionLimits(30, 13, 12));
        assertThrows(IllegalArgumentException.class, () -> new Query.ExecutionLimits(30, 8, Long.MAX_VALUE));
        var policy = new Query.ExecutionLimits(30, Long.MAX_VALUE - 1, Long.MAX_VALUE - 1);
        new Query.ResultBudget(policy).addRow(List.of("中文", 1L));
    }

    @Test void budget_integralValues_preserveExactDecimalBoundaries() {
        for (long value : new long[]{Long.MIN_VALUE, Long.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, 0})
            assertNumberBudget(value);
        for (long power = 1; ; power *= 10) {
            for (long value : new long[]{power - 1, power, power + 1, -power + 1, -power, -power - 1})
                assertNumberBudget(value);
            if (power > Long.MAX_VALUE / 10) break;
        }
        var random = new java.util.Random(4901);
        for (int i = 0; i < 1_000; i++) {
            assertNumberBudget(random.nextLong());
            assertNumberBudget(random.nextInt());
            assertNumberBudget((short) random.nextInt());
            assertNumberBudget((byte) random.nextInt());
        }
    }

    @Test void budget_otherNumberTypes_preserveTheirOwnRepresentation() {
        for (Number value : List.<Number>of(new java.math.BigInteger("170141183460469231731687303715884105727"),
                new java.math.BigDecimal("1.0000E+100"), new java.math.BigDecimal("-0.00000100"),
                0.0, -0.0, 1.0e100, Float.MIN_VALUE, Float.NaN, Double.POSITIVE_INFINITY,
                new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE))) {
            assertNumberBudget(value);
        }
    }

    private static void assertNumberBudget(Number value) {
        // 独立使用原十进制表示核对公开预算边界，覆盖恰好通过、少1字节和累计超限。
        int size = value.toString().length() + 3;
        new Query.ResultBudget(new Query.ExecutionLimits(30, size, size)).addRow(List.of(value));
        var row = assertThrows(Query.ResultLimit.class,
                () -> new Query.ResultBudget(new Query.ExecutionLimits(30, size - 1, size)).addRow(List.of(value)),
                () -> "数值边界计数不符：" + value);
        assertEquals("ROW_BYTES", row.limit().constraint());
        assertEquals(size, row.limit().observed());
        var budget = new Query.ResultBudget(new Query.ExecutionLimits(30, size, 2L * size - 1));
        budget.addRow(List.of(value));
        var total = assertThrows(Query.ResultLimit.class, () -> budget.addRow(List.of(value)));
        assertEquals("RESULT_BYTES", total.limit().constraint());
        assertEquals(2L * size, total.limit().observed());
    }

    @Test
    void execute_bigInteger_usesExactDecimalBindingWithoutChangingOtherParameters() throws Exception {
        var db = mock(Connection.class);
        var stmt = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(db.prepareStatement("SELECT ?,?")).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        var integer = new java.math.BigInteger("170141183460469231731687303715884105727");
        Query.execute(db, new Compiler.Plan("SELECT ?,?", List.of(integer, 7L)));
        verify(stmt).setQueryTimeout(Query.DEFAULT_TIMEOUT_SECONDS);
        verify(stmt).setBigDecimal(1, new java.math.BigDecimal(integer));
        verify(stmt, never()).setObject(1, integer);
        verify(stmt).setObject(2, 7L);
        verify(rows).close();
        verify(stmt).close();
    }

    @Test
    void execute_largeCell_failsAndClosesJdbcResources() throws Exception {
        var db = mock(Connection.class);
        var stmt = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(db.prepareStatement("SELECT content")).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn("中".repeat(180_000));
        assertThrows(Query.ResultLimit.class, () -> Query.execute(db, new Compiler.Plan("SELECT content", List.of())));
        verify(stmt).setFetchSize(Integer.MIN_VALUE);
        verify(rows).close();
        verify(stmt).close();
        verify(db, never()).close();
    }

    @Test
    void execute_signedLongPreservesNullsAndKeepsUnsignedValuesExact() throws Exception {
        var db = mock(Connection.class);
        var stmt = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(db.prepareStatement("SELECT ids")).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnType(anyInt())).thenReturn(Types.BIGINT);
        when(metadata.isSigned(1)).thenReturn(true);
        when(metadata.getColumnClassName(1)).thenReturn(Long.class.getName());
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getLong(1)).thenReturn(Long.MIN_VALUE, 0L, Long.MAX_VALUE);
        when(rows.wasNull()).thenReturn(false, true, false);
        var id = new java.math.BigInteger("18446744073709551615");
        when(rows.getObject(2)).thenReturn(id);
        var shape = new ResultShape(List.of(new ResultShape.Key(1), new ResultShape.Scalar()));
        var actual = Query.execute(db, new Compiler.Plan("SELECT ids", List.of(), shape));
        assertEquals(List.of(List.of(Long.MIN_VALUE, id), java.util.Arrays.asList(null, id),
                List.of(Long.MAX_VALUE, id)), actual);
        verify(rows, never()).getLong(2);
        verify(rows, never()).getObject(1);
    }

    @Test
    void budget_sameCandidateCountsIndependentlyAcrossLayers() {
        var limits = new Query.ExecutionLimits(30, 8, 15);
        var all = new Query.ResultBudget(limits);
        new Query.ResultBudget(limits).addRow(List.of("abc"), all);
        var second = new Query.ResultBudget(limits);
        var error = assertThrows(Query.ResultLimit.class, () -> second.addRow(List.of("abc"), all));
        assertEquals("RESULT_BYTES", error.limit().constraint());
        assertEquals(16, error.limit().observed());
        assertThrows(IllegalArgumentException.class, () -> second.addRow(List.of(), new Query.ResultBudget()));
    }

    @Test
    void budget_manySmallRows_exceedsTotalWithoutExceedingRowLimit() {
        var budget = new Query.ResultBudget();
        var row = List.<Object>of("a".repeat(256 * 1024));
        for (int i = 0; i < 31; i++) budget.addRow(row);
        assertThrows(Query.ResultLimit.class, () -> budget.addRow(row));
    }

    @Test
    void budget_jsonEscapesAndUnicode_countTowardLimit() {
        var budget = new Query.ResultBudget();
        budget.addRow(List.of("😀中文", 12L, new byte[]{1, 2}));
        assertThrows(Query.ResultLimit.class, () -> budget.addRow(List.of("\u0001".repeat(90_000))));
    }

    @Test
    void budget_graphPropertiesAndIdentity_cannotBypassResultLimit() {
        var vertex = new GraphValue.Vertex("v:person:x", "x", List.of("person"),
                java.util.Map.of("content", "中".repeat(180_000)));
        assertThrows(Query.ResultLimit.class, () -> new Query.ResultBudget().addRow(List.of(vertex)));
    }
}
