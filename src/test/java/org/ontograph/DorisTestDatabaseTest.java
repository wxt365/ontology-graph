package org.ontograph;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DorisTestDatabaseTest {
    @Test
    void close_bodyConnectionIsClosed_preservesOriginalAndDropsWithIndependentConnection() throws Exception {
        var factory = mock(DorisTestDatabase.Connections.class);
        var create = mock(Connection.class);
        var createStatement = mock(Statement.class);
        var cleanup = mock(Connection.class);
        var cleanupStatement = mock(Statement.class);
        when(factory.open()).thenReturn(create, cleanup);
        when(create.createStatement()).thenReturn(createStatement);
        when(cleanup.createStatement()).thenReturn(cleanupStatement);
        var body = mock(Connection.class);
        var bodyStatement = mock(Statement.class);
        when(body.createStatement()).thenReturn(bodyStatement);
        var original = new SQLException("原查询已失败", "08S01");
        doThrow(new SQLException("原连接已失效")).when(bodyStatement).execute(startsWith("DROP"));
        String[] name = new String[1];
        var failure = assertThrows(SQLException.class, () -> {
            try (var database = DorisTestDatabase.create("owned", factory); body; bodyStatement) {
                name[0] = database.name();
                body.close();
                throw original;
            }
        });
        assertSame(original, failure);
        assertEquals(0, failure.getSuppressed().length);
        verify(factory, times(2)).open();
        verify(createStatement).execute("CREATE DATABASE " + name[0]);
        verify(cleanupStatement).execute("DROP DATABASE " + name[0]);
        verify(bodyStatement, never()).execute(anyString());
        verify(cleanup).close();
        verify(cleanupStatement).close();
    }

    @Test
    void close_cleanupAlsoFails_keepsItSuppressedOnOriginalFailure() throws Exception {
        var factory = mock(DorisTestDatabase.Connections.class);
        var create = mock(Connection.class);
        var statement = mock(Statement.class);
        when(factory.open()).thenReturn(create).thenThrow(new SQLException("清理连接不可用", "08001"));
        when(create.createStatement()).thenReturn(statement);
        var original = new AssertionError("原断言失败");
        var failure = assertThrows(AssertionError.class, () -> {
            try (var database = DorisTestDatabase.create("owned", factory)) { throw original; }
        });
        assertSame(original, failure);
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("08001", ((SQLException) failure.getSuppressed()[0]).getSQLState());
        verify(factory, times(2)).open();
    }

    @Test
    void close_successfulBodyButDropFails_doesNotReportSuccessOrRetry() throws Exception {
        var factory = mock(DorisTestDatabase.Connections.class);
        var create = mock(Connection.class);
        var cleanup = mock(Connection.class);
        var statement = mock(Statement.class);
        var drop = mock(Statement.class);
        when(factory.open()).thenReturn(create, cleanup);
        when(create.createStatement()).thenReturn(statement);
        when(cleanup.createStatement()).thenReturn(drop);
        var expected = new SQLException("DROP失败");
        when(drop.execute(anyString())).thenThrow(expected);
        var database = DorisTestDatabase.create("owned", factory);
        assertSame(expected, assertThrows(SQLException.class, database::close));
        database.close();
        verify(factory, times(2)).open();
        verify(drop, times(1)).execute("DROP DATABASE " + database.name());
    }

    @Test
    void create_failedCreation_doesNotDropUnconfirmedDatabase() throws Exception {
        var factory = mock(DorisTestDatabase.Connections.class);
        var create = mock(Connection.class);
        var statement = mock(Statement.class);
        when(factory.open()).thenReturn(create);
        when(create.createStatement()).thenReturn(statement);
        var failure = new SQLException("CREATE失败");
        when(statement.execute(anyString())).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, () -> DorisTestDatabase.create("owned", factory)));
        verify(factory, times(1)).open();
        verify(statement).close();
        verify(create).close();
        verify(statement, never()).execute(startsWith("DROP"));
        assertThrows(IllegalArgumentException.class, () -> DorisTestDatabase.create("unsafe;drop", factory));
    }

    @Test
    void create_connectionCloseFailsAfterCreation_cleansOwnedDatabaseAndPreservesBothFailures() throws Exception {
        var factory = mock(DorisTestDatabase.Connections.class);
        var create = mock(Connection.class);
        var statement = mock(Statement.class);
        when(factory.open()).thenReturn(create).thenThrow(new SQLException("清理连接失败"));
        when(create.createStatement()).thenReturn(statement);
        var original = new SQLException("创建连接关闭失败");
        doThrow(original).when(create).close();
        var failure = assertThrows(SQLException.class, () -> DorisTestDatabase.create("owned", factory));
        assertSame(original, failure);
        assertEquals(1, failure.getSuppressed().length);
        verify(factory, times(2)).open();
    }
}
