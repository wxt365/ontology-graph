package org.ontograph.service;

import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;

/** 共用执行额度前的有界等待，避免少量超额客户端不断快速拒绝并争抢活跃请求的CPU。 */
final class QueryAdmission {
    private final Semaphore slots;
    private final Semaphore waiting;
    private final int waitTimeoutMs;

    QueryAdmission(Semaphore slots, QueryAdmissionLimits limits) {
        this.slots = Objects.requireNonNull(slots);
        waiting = new Semaphore(limits.maxQueued());
        waitTimeoutMs = limits.waitTimeoutMs();
    }

    void acquire(QueryCancellation cancellation) throws SQLException {
        if (cancellation != null) cancellation.check();
        boolean acquired = false;
        try {
            // timed tryAcquire尊重公平信号量的等待次序，避免新请求越过已等待的请求。
            acquired = slots.tryAcquire(0, TimeUnit.MILLISECONDS);
            if (!acquired) {
                if (waitTimeoutMs == 0 || !waiting.tryAcquire()) throw new Query.Busy();
                try {
                    acquired = slots.tryAcquire(waitTimeoutMs, TimeUnit.MILLISECONDS);
                } finally {
                    waiting.release();
                }
                if (cancellation != null) cancellation.check();
                if (!acquired) throw new Query.Busy();
            }
            if (cancellation != null) cancellation.check();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (cancellation != null) cancellation.check();
            throw new SQLException("等待查询额度时被中断", "57014", error);
        } catch (SQLException | RuntimeException | Error error) {
            if (acquired) slots.release();
            throw error;
        }
    }

    void release() {
        slots.release();
    }

    boolean waits() {
        return waitTimeoutMs > 0;
    }
}
