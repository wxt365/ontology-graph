package org.ontograph.service;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.observability.MetadataMetrics;
import org.ontograph.observability.QueryMetrics;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.ontograph.observability.MetadataMetrics.Operation.PUBLISH;
import static org.ontograph.observability.MetadataMetrics.Operation.QUALITY_CHECK;

/**
 * 使用可控时钟检查真实资源作用域；不连接Doris，不延长查询期限。
 */
class DorisMetadataExecutionTest {
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private final DataSource pool = mock(DataSource.class);
    private final Connection db = mock(Connection.class);
    private final Semaphore slots = new Semaphore(1);
    private final MetadataMetrics metrics = new QueryMetrics(registry, 0).metadata();
    private final DorisMetadataExecution execution = new DorisMetadataExecution(
            pool, slots, metrics);

    @AfterEach
    void close() {
        registry.close();
    }

    private void idle() {
        assertEquals(1, slots.availablePermits());
        for (var gauge : registry.get("ontograph.metadata.active").gauges()) assertEquals(0, gauge.value());
        for (var gauge : registry.get("ontograph.metadata.stage.active").gauges()) assertEquals(0, gauge.value());
        assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
    }

    private double active(String stage) {
        return registry.get("ontograph.metadata.stage.active")
                .tags("operation", "publish", "stage", stage).gauge().value();
    }

    private void total(String operation, String outcome, long count) {
        assertEquals(count, registry.get("ontograph.metadata.duration")
                .tags("operation", operation, "outcome", outcome).timer().count());
    }

    private void stage(String stage, String outcome, long count, long millis) {
        var timer = registry.get("ontograph.metadata.stage.duration")
                .tags("operation", "publish", "stage", stage, "outcome", outcome).timer();
        assertEquals(count, timer.count());
        assertEquals(millis, timer.totalTime(TimeUnit.MILLISECONDS));
    }

    @Test
    void run_success_measuresPoolWorkAndCloseSeparately() throws Exception {
        when(pool.getConnection()).thenAnswer(call -> {
            assertEquals(1, active("acquire"));
            assertEquals(0, slots.availablePermits());
            clock.add(Duration.ofMillis(20));
            return db;
        });
        doAnswer(call -> {
            assertEquals(1, active("release"));
            assertEquals(0, active("execute"));
            clock.add(Duration.ofMillis(7));
            return null;
        }).when(db).close();
        int result = execution.run(PUBLISH, connection -> {
            assertSame(db, connection);
            assertEquals(1, active("execute"));
            assertEquals(0, active("acquire"));
            clock.add(Duration.ofMillis(30));
            return 42;
        });
        assertEquals(42, result);
        stage("acquire", "success", 1, 20);
        stage("admission", "success", 1, 0);
        stage("execute", "success", 1, 30);
        stage("release", "success", 1, 7);
        total("publish", "success", 1);
        assertEquals(57, registry.get("ontograph.metadata.duration")
                .tags("operation", "publish", "outcome", "success").timer().totalTime(TimeUnit.MILLISECONDS));
        verify(db).close();
        idle();
    }

    @Test
    void run_acquireTimeout_keepsOriginalFailureAndDoesNotPretendWorkRan() throws Exception {
        var error = new SQLTimeoutException("不能记录连接地址");
        when(pool.getConnection()).thenThrow(error);
        assertSame(error, assertThrows(SQLTimeoutException.class, () -> execution.run(PUBLISH, connection -> {
            fail("借连接失败不得执行回调");
            return null;
        })));
        total("publish", "timeout", 1);
        stage("acquire", "error", 1, 0);
        stage("execute", "error", 0, 0);
        stage("release", "error", 0, 0);
        verifyNoInteractions(db);
        idle();
    }

    @Test
    void run_executeAndCloseFail_preservesSuppressedFailureAndLogsOnlySafeCodes() throws Exception {
        var appender = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(MetadataMetrics.class);
        appender.start();
        logger.addAppender(appender);
        try {
            when(pool.getConnection()).thenReturn(db);
            var primary = new SQLException("秘密SQL和表名", "HY000", 1234);
            var closing = new SQLException("秘密关闭错误");
            doThrow(closing).when(db).close();
            var error = assertThrows(SQLException.class, () -> execution.run(PUBLISH, connection -> {
                throw primary;
            }));
            assertSame(primary, error);
            assertTrue(Arrays.asList(error.getSuppressed()).contains(closing));
            total("publish", "doris_error", 1);
            stage("execute", "error", 1, 0);
            stage("release", "error", 1, 0);
            assertEquals(1, appender.list.size());
            var event = appender.list.getFirst();
            var log = event.getFormattedMessage();
            assertTrue(log.contains("failureStage=execute"));
            assertTrue(log.contains("sqlState=HY000 vendorCode=1234 releaseFailed=true"));
            assertFalse(log.contains("秘密"));
            assertNull(event.getThrowableProxy(), "不得附带包含原始SQL的异常栈");
            idle();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void run_onlyCloseFails_doesNotCountSuccessfulReturn() throws Exception {
        when(pool.getConnection()).thenReturn(db);
        var error = new SQLException("关闭失败");
        doThrow(error).when(db).close();
        assertSame(error, assertThrows(SQLException.class, () -> execution.runSql(PUBLISH, connection -> 1)));
        stage("execute", "success", 1, 0);
        stage("release", "error", 1, 0);
        total("publish", "success", 0);
        total("publish", "doris_error", 1);
        idle();
    }

    @Test
    void run_busy_rejectsWithoutBorrowingOrInventingStageWork() throws Exception {
        slots.acquire();
        try {
            assertThrows(Query.Busy.class, () -> execution.runSql(PUBLISH, connection -> 1));
            total("publish", "busy", 1);
            stage("acquire", "error", 0, 0);
            stage("admission", "error", 1, 0);
            verifyNoInteractions(pool);
        } finally {
            slots.release();
        }
        idle();
    }

    @Test
    void run_waitingAdmission_isVisibleAndDoesNotBorrowUntilSlotReleased() throws Exception {
        var shared = new Semaphore(0, true);
        var admission = new QueryAdmission(shared, new QueryAdmissionLimits(1, 1000));
        var bounded = new DorisMetadataExecution(pool, admission, metrics);
        when(pool.getConnection()).thenReturn(db);
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> bounded.runSql(PUBLISH, connection -> 7));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!shared.hasQueuedThreads() && System.nanoTime() < deadline) Thread.sleep(1);
            assertTrue(shared.hasQueuedThreads());
            assertEquals(1, active("admission"));
            assertEquals(0, active("acquire"));
            verifyNoInteractions(pool);
            clock.add(Duration.ofMillis(17));
            shared.release();
            assertEquals(7, pending.get(2, TimeUnit.SECONDS));
            stage("admission", "success", 1, 17);
            assertEquals(1, shared.availablePermits());
        } finally {
            shared.release();
        }
    }

    @Test
    void run_cancelledBeforeEntry_neverBorrowsAndRecordsCancellation() {
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class,
                () -> execution.run(QUALITY_CHECK, cancellation, (connection, token) -> 1));
        total("quality_check", "cancelled", 1);
        verifyNoInteractions(pool);
        idle();
    }

    @Test
    void run_cancelledDuringAcquire_closesWithoutCallingWorkAndCanBeUsedAgain() throws Exception {
        var cancellation = new QueryCancellation();
        when(pool.getConnection()).thenAnswer(call -> {
            cancellation.cancel();
            return db;
        });
        assertThrows(QueryCancellation.Cancelled.class,
                () -> execution.run(QUALITY_CHECK, cancellation, (connection, token) -> {
                    fail("已取消时不得运行质量扫描");
                    return null;
                }));
        total("quality_check", "cancelled", 1);
        int result = execution.runSql(PUBLISH, connection -> 7);
        assertEquals(7, result);
        verify(db, times(2)).close();
        idle();
    }

    @Test
    void run_ioAndFatalFailure_bothCloseAndReleaseWithoutWrapping() throws Exception {
        when(pool.getConnection()).thenReturn(db);
        var io = new IOException("持久化失败");
        var fatal = new AssertionError("回调中断");
        assertSame(io, assertThrows(IOException.class, () -> execution.run(PUBLISH, connection -> {
            throw io;
        })));
        assertSame(fatal, assertThrows(AssertionError.class,
                () -> execution.run(PUBLISH, connection -> {
                    throw fatal;
                })));
        total("publish", "error", 2);
        verify(db, times(2)).close();
        idle();
    }

    @Test
    void run_nullCancellation_rejectsWithoutBorrowing() {
        assertThrows(NullPointerException.class,
                () -> execution.run(QUALITY_CHECK, null, (connection, token) -> 1));
        verifyNoInteractions(pool);
        idle();
    }
}
