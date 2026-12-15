package org.ontograph.service;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;

import static org.junit.jupiter.api.Assertions.*;

class QueryAdmissionWaitTest {
    private static void queued(Semaphore slots) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!slots.hasQueuedThreads() && System.nanoTime() < until) Thread.sleep(1);
        assertTrue(slots.hasQueuedThreads());
    }

    @Test
    void acquire_boundedWait_reusesReleasedSlotAndRejectsExcessWaiters() throws Exception {
        var slots = new Semaphore(0, true);
        var admission = new QueryAdmission(slots, new QueryAdmissionLimits(1, 1000));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> { admission.acquire(new QueryCancellation()); return true; });
            queued(slots);
            assertThrows(Query.Busy.class, () -> admission.acquire(new QueryCancellation()));
            slots.release();
            assertTrue(first.get(2, TimeUnit.SECONDS));
            assertEquals(0, slots.availablePermits());
            admission.release();
            admission.acquire(new QueryCancellation());
            admission.release();
            assertEquals(1, slots.availablePermits());
        }
    }

    @Test
    void acquire_cancelledWait_releasesBothExecutionAndWaitingCapacity() throws Exception {
        var slots = new Semaphore(0, true);
        var admission = new QueryAdmission(slots, new QueryAdmissionLimits(1, 1000));
        var cancellation = new QueryCancellation();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> { admission.acquire(cancellation); return true; });
            queued(slots);
            cancellation.cancel();
            slots.release();
            assertInstanceOf(QueryCancellation.Cancelled.class,
                    assertThrows(ExecutionException.class, () -> first.get(2, TimeUnit.SECONDS)).getCause());
            assertEquals(1, slots.availablePermits());
            admission.acquire(new QueryCancellation());
            admission.release();
        }
    }

    @Test
    void acquire_timeoutOrDisabledQueue_neverLeaksPermit() throws Exception {
        var slots = new Semaphore(0, true);
        var admission = new QueryAdmission(slots, new QueryAdmissionLimits(1, 10));
        assertThrows(Query.Busy.class, () -> admission.acquire(null));
        slots.release();
        admission.acquire(null);
        admission.release();
        assertEquals(1, slots.availablePermits());
        assertThrows(Query.Busy.class, () -> new QueryAdmission(new Semaphore(0), QueryAdmissionLimits.IMMEDIATE).acquire(null));
    }

    @Test
    void acquire_interruptedWait_preservesInterruptAndWaitingCapacity() throws Exception {
        var slots = new Semaphore(0, true);
        var admission = new QueryAdmission(slots, new QueryAdmissionLimits(1, 1000));
        var failure = new AtomicReference<Throwable>();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var worker = Thread.ofPlatform().start(() -> {
            try { admission.acquire(null); }
            catch (Throwable error) { failure.set(error); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        queued(slots);
        worker.interrupt();
        worker.join(2000);
        assertInstanceOf(java.sql.SQLException.class, failure.get());
        assertTrue(interrupted.get());
        slots.release();
        admission.acquire(null);
        admission.release();
        assertEquals(1, slots.availablePermits());
    }
}
