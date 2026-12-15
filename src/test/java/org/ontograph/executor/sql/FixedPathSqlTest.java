package org.ontograph.executor.sql;

import java.sql.*;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.ontograph.executor.frontier.VariablePathTest.rows;

class FixedPathSqlTest {
    @Test
    void execute_keepsSqlTimeoutCancellationAndByteLimits() throws Exception {
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        var result = rows(List.of(List.of("result")), 1);
        when(statement.executeQuery()).thenReturn(result);
        var query = new FixedPathSql(new Compiler.Plan("SELECT 1", List.of()), 5000);
        assertEquals(List.of(List.of("result")), query.execute(db, new QueryCancellation(), Query.ExecutionLimits.DEFAULT));
        verify(statement).setQueryTimeout(5);
        verify(statement).close();

        var cancelled = new QueryCancellation();
        cancelled.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> query.execute(mock(Connection.class), cancelled));
        var oversized = rows(List.of(List.of("oversized")), 1);
        when(statement.executeQuery()).thenReturn(oversized);
        assertThrows(Query.ResultLimit.class, () -> query.execute(db, new QueryCancellation(), new Query.ExecutionLimits(30, 4, 16)));
    }

    @Test
    void execute_totalDeadlineStillAppliesWhenJdbcRoundsToWholeSeconds() throws Exception {
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(call -> {
            Thread.sleep(150);
            return rows(List.of(List.of(1L)), 1);
        });
        var query = new FixedPathSql(new Compiler.Plan("SELECT 1", List.of()), 100);
        assertThrows(Query.ExecutionTimeout.class, () -> query.execute(db, new QueryCancellation()));
        verify(statement).close();
    }
}
