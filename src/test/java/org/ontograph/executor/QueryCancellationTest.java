package org.ontograph.executor;

import java.sql.*;
import java.util.List;
import java.util.concurrent.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.sql.Query;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QueryCancellationTest {
    @Test
    void registration_mysqlFailoverProxy_cancelsPhysicalStatementWithoutWaitingForExecutionLock() throws Exception {
        var wrapper = mock(PreparedStatement.class);
        var physical = mock(com.mysql.cj.jdbc.StatementImpl.class);
        when(wrapper.isWrapperFor(com.mysql.cj.jdbc.StatementImpl.class)).thenReturn(true);
        when(wrapper.unwrap(com.mysql.cj.jdbc.StatementImpl.class)).thenReturn(physical);
        var cancelled = new CountDownLatch(1);
        doAnswer(call -> {
            cancelled.countDown();
            return null;
        }).when(physical).cancel();
        var context = new QueryCancellation();
        try (var scope = context.register(wrapper)) {
            context.cancel();
            assertTrue(cancelled.await(3, TimeUnit.SECONDS), "取消未绕过多FE代理的执行锁");
        }
        verify(wrapper, never()).cancel();
        verify(physical, atLeastOnce()).cancel();
        verify(physical, never()).close();
    }

    @Test
    void registration_unwrapFailure_doesNotLeaveAnActiveCancellation() throws Exception {
        var wrapper = mock(Statement.class);
        when(wrapper.isWrapperFor(com.mysql.cj.jdbc.StatementImpl.class)).thenReturn(true);
        when(wrapper.unwrap(com.mysql.cj.jdbc.StatementImpl.class)).thenThrow(new SQLException("无法取得物理语句"));
        var context = new QueryCancellation();
        assertThrows(SQLException.class, () -> context.register(wrapper));
        context.cancel();
        verify(wrapper, never()).cancel();
    }

    @Test
    void execute_cancelledBeforeStart_neverTouchesConnection() throws Exception {
        var db = mock(Connection.class);
        var context = new QueryCancellation();
        context.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> Query.execute(db,
                new Compiler.Plan("SELECT 1", List.of()), 5, context));
        verifyNoInteractions(db);
    }

    @Test
    void cancel_duringExecution_callsCancelAndClosesStatementBeforeReuse() throws Exception {
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var entered = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var context = new QueryCancellation();
        when(db.prepareStatement("SELECT slow")).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(invocation -> {
            entered.countDown();
            if (!cancelled.await(5, TimeUnit.SECONDS)) throw new AssertionError("取消未到达 JDBC");
            throw new SQLException("语句已终止", "70100");
        });
        doAnswer(invocation -> {
            cancelled.countDown();
            return null;
        }).when(statement).cancel();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = executor.submit(() -> Query.execute(db, new Compiler.Plan("SELECT slow", List.of()), 5, context));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            context.cancel();
            assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class,
                    () -> pending.get(5, TimeUnit.SECONDS)).getCause());
        }
        verify(statement, atLeastOnce()).cancel();
        verify(statement).close();
        verify(db, never()).close();
    }

    @Test
    void registration_cancelBeforeExecute_retriesUntilExecutionCanObserveIt() throws Exception {
        var statement = mock(Statement.class);
        var retries = new CountDownLatch(2);
        doAnswer(invocation -> {
            retries.countDown();
            return null;
        }).when(statement).cancel();
        var context = new QueryCancellation();
        try (var scope = context.register(statement)) {
            context.cancel();
            context.cancel();
            assertTrue(retries.await(5, TimeUnit.SECONDS));
        }
        assertThrows(QueryCancellation.Cancelled.class, () -> context.register(mock(Statement.class)));
    }

    @Test
    void registration_closing_waitsForInFlightCancellationBeforeAllowingStatementClose() throws Exception {
        var statement = mock(Statement.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试未释放取消调用");
            return null;
        }).when(statement).cancel();
        var context = new QueryCancellation();
        var scope = context.register(statement);
        context.cancel();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var closing = executor.submit(scope::close);
            try {
                assertThrows(TimeoutException.class, () -> closing.get(100, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }
            closing.get(5, TimeUnit.SECONDS);
        }
        verify(statement, times(1)).cancel();
    }

    @Test
    void cancel_afterScopeClosed_neverCancelsReturnedConnection() throws Exception {
        var statement = mock(Statement.class);
        var context = new QueryCancellation();
        context.register(statement).close();
        context.cancel();
        verify(statement, never()).cancel();
    }

    @Test
    void cancel_jdbcFailure_preservesDiagnosticAndStillSignalsCancelled() throws Exception {
        var statement = mock(Statement.class);
        var invoked = new CountDownLatch(1);
        doAnswer(invocation -> {
            invoked.countDown();
            throw new SQLException("取消连接失败", "08006", 7);
        }).when(statement).cancel();
        var context = new QueryCancellation();
        try (var scope = context.register(statement)) {
            assertThrows(IllegalStateException.class, () -> context.register(mock(Statement.class)));
            context.cancel();
            assertTrue(invoked.await(5, TimeUnit.SECONDS));
        }
        var error = assertThrows(QueryCancellation.Cancelled.class, context::check);
        assertEquals("08006", ((SQLException) error.getSuppressed()[0]).getSQLState());
    }
}
