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
