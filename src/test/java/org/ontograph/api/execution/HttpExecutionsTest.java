package org.ontograph.api.execution;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.QueryCancellation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpExecutionsTest {
    @Test
    void expiredQueryRevision_recordsFailureWithoutReplayingTheExecution() throws Exception {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        assertThrows(org.ontograph.workbench.QueryAssets.RevisionExpired.class,
                () -> registry.run("example", id, "user", path, c -> {
                    throw new org.ontograph.workbench.QueryAssets.RevisionExpired();
                }));
        assertEquals(HttpExecutions.State.FAILED, registry.status("example", id, "user").state());
        assertEquals("QUERY_REVISION_EXPIRED", registry.status("example", id, "user").errorCode());
        assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", id, "user", path, c -> 1));
    }

    @Test
    void draining_registeredReservationCanFinishButUnconfirmedOrNewWorkCannotRun() throws Exception {
        var props = new org.ontograph.cluster.ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);
        var admission = new org.ontograph.cluster.WorkAdmission(props);
        var identity = new org.ontograph.cluster.InstanceIdentity();
        var registry = new HttpExecutions(8, 30000, 120000, identity, admission);
        registry.reserve("example", id, "user", path);
        admission.drain();
        assertEquals(Integer.valueOf(1), registry.<Integer>run("example", id, "user", path, c -> 1));
        assertEquals("CLUSTER_NOT_ACCEPTING", assertThrows(HttpExecutions.Failure.class, () -> registry.reserve("example", UUID.randomUUID().toString(), "user", path)).code());
        String accepted = UUID.randomUUID().toString();
        registry.reserveRegistered("example", accepted, "user", path, true);
        assertEquals("EXECUTION_RESERVATION_PENDING", assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", accepted, "user", path, c -> 2)).code());
        registry.confirm("example", accepted, "user");
        assertEquals(Integer.valueOf(2), registry.<Integer>run("example", accepted, "user", path, c -> 2));
        assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", null, "user", path, c -> 3));
    }

    final String id = "00000000-0000-4000-8000-000000000001", path = "/graphs/example/query";

    HttpExecutions registry() {
        return new HttpExecutions(8, 30000, 120000);
    }

    @Test
    void contextClosing_cancelsBeforeOtherCloseListenersAndIgnoresChildContext() {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        var observed = new AtomicReference<HttpExecutions.State>();
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean("httpExecutions", HttpExecutions.class, () -> registry);
            class Drain implements org.springframework.context.ApplicationListener<org.springframework.context.event.ContextClosedEvent>, org.springframework.core.Ordered {
                public int getOrder() {
                    return 0;
                }

                public void onApplicationEvent(org.springframework.context.event.ContextClosedEvent event) {
                    if (event.getApplicationContext() == context)
                        observed.set(registry.status("example", id, "user").state());
                }
            }
            context.addApplicationListener(new Drain());
            context.refresh();
            try (var child = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                child.setParent(context);
                child.refresh();
            }
            assertEquals(HttpExecutions.State.RESERVED, registry.status("example", id, "user").state());
        }
        assertEquals(HttpExecutions.State.CANCELLED, observed.get(), "取消必须先于可能等待在途HTTP的关闭监听器");
    }

    @Test
    void reserveCancelBeforeArrival_tombstonePreventsLateExecutionAndRetry() throws Exception {
        var registry = registry();
        var reserved = registry.reserve("example", id, "user", path);
        assertEquals(HttpExecutions.State.RESERVED, reserved.state());
        assertEquals(reserved, registry.reserve("example", id, "user", path));
        assertEquals(HttpExecutions.State.CANCELLED, registry.cancel("example", id, "user").state());
        var invoked = new AtomicBoolean();
        assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", id, "user", path, c -> {
            invoked.set(true);
            return 1;
        }));
        assertFalse(invoked.get());
        assertEquals(HttpExecutions.State.CANCELLED, registry.reserve("example", id, "user", path).state());
    }

    @Test
    void completedSuccessCannotBecomeCancelledOrBeExecutedTwice() throws Exception {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        assertEquals(Integer.valueOf(7), registry.<Integer>run("example", id, "user", path, c -> 7));
        assertEquals(HttpExecutions.State.SUCCEEDED, registry.cancel("example", id, "user").state());
        assertEquals("EXECUTION_CONFLICT", assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", id, "user", path, c -> 8)).code());
        assertNull(registry.status("example", id, "user").errorCode());
        assertThrows(HttpExecutions.Failure.class, () -> registry.requireInstance(UUID.randomUUID().toString()));
        registry.requireInstance(registry.status("example", id, "user").instanceId());
    }

    @Test
    void cancellationRequestDoesNotConfirmUntilScopeCloses_andCancellationErrorIsNotHidden() throws Exception {
        for (boolean failed : List.of(false, true)) {
            var registry = registry();
            registry.reserve("example", id, "user", path);
            var entered = new CountDownLatch(1);
            var cancellationCalled = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var statement = mock(Statement.class);
            doAnswer(invocation -> {
                cancellationCalled.countDown();
                if (failed) throw new SQLException("secret", "08006");
                return null;
            }).when(statement).cancel();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var work = executor.submit(() -> registry.run("example", id, "user", path, c -> {
                    try (var registered = c.register(statement)) {
                        entered.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试未释放执行");
                        } catch (InterruptedException e) {
                            throw new SQLException(e);
                        }
                        c.check();
                        return 1;
                    }
                }));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(HttpExecutions.State.CANCEL_REQUESTED, registry.cancel("example", id, "user").state());
                assertTrue(cancellationCalled.await(5, TimeUnit.SECONDS));
                assertNull(registry.status("example", id, "user").finishedAt());
                registry.cancel("example", id, "user");
                release.countDown();
                assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class, () -> work.get(5, TimeUnit.SECONDS)).getCause());
                assertEquals(failed ? HttpExecutions.State.CANCEL_UNCONFIRMED : HttpExecutions.State.CANCELLED, registry.status("example", id, "user").state());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void ownershipAndExactPathAreEnforced_beforeExecution() throws Exception {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> registry.cancel("example", id, "other")).status());
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> registry.status("other", id, "user")).status());
        assertThrows(HttpExecutions.Failure.class, () -> registry.run("example", id, "user", path + "/extra", c -> 1));
        for (String invalid : List.of("/graphs/other/query", "/graphs/example/schema", "/workbench/api/graphs/example/draft/validate", path + "?x=1", "https://example.com"))
            assertThrows(IllegalArgumentException.class, () -> registry.reserve("example", UUID.randomUUID().toString(), "user", invalid));
        assertThrows(IllegalArgumentException.class, () -> registry.reserve("example", "invalid", "user", path));
        assertEquals(HttpExecutions.State.RESERVED, registry.reserve("example", UUID.randomUUID().toString(), "user", "/workbench/api/graphs/example/exploration/vertex").state());
    }

    @Test
    void cancelledWorkWithResourceCloseFailureCannotClaimCleanCancellation() throws Exception {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        assertThrows(QueryCancellation.Cancelled.class, () -> registry.run("example", id, "user", path, c -> {
            c.cancel();
            try (var resource = c.closing(() -> {
                throw new SQLException("关闭失败");
            })) {
                c.check();
                return 0;
            }
        }));
        assertEquals(HttpExecutions.State.CANCEL_UNCONFIRMED, registry.status("example", id, "user").state());
    }

    @Test
    void boundedRegistryExpiresReservationsAndRetainsActiveUntilCompletion() throws Exception {
        var time = new AtomicLong();
        var registry = new HttpExecutions(1, 100, 1000, time::get);
        registry.reserve("example", id, "user", path);
        assertEquals("EXECUTION_REGISTRY_FULL", assertThrows(HttpExecutions.Failure.class, () -> registry.reserve("example", UUID.randomUUID().toString(), "user", path)).code());
        time.set(100_000_000);
        assertEquals(HttpExecutions.State.EXPIRED, registry.status("example", id, "user").state());
        time.addAndGet(1_000_000_000);
        assertEquals(404, assertThrows(HttpExecutions.Failure.class, () -> registry.status("example", id, "user")).status());
        registry.reserve("example", id, "user", path);
        assertEquals(Integer.valueOf(3), registry.<Integer>run("example", id, "user", path, c -> {
            time.addAndGet(10_000_000_000L);
            assertEquals(HttpExecutions.State.RUNNING, registry.status("example", id, "user").state());
            return 3;
        }));
    }

    @Test
    void workFailureAndShutdownPreserveTerminalStateWithoutPayload() throws Exception {
        var registry = registry();
        registry.reserve("example", id, "user", path);
        assertThrows(SQLException.class, () -> registry.run("example", id, "user", path, c -> {
            throw new SQLException("sensitive database details");
        }));
        var status = registry.status("example", id, "user");
        assertEquals(HttpExecutions.State.FAILED, status.state());
        assertEquals("DORIS_ERROR", status.errorCode());
        assertFalse(status.toString().contains("sensitive"));
        String second = UUID.randomUUID().toString();
        registry.reserve("example", second, "user", path);
        registry.close();
        assertEquals(HttpExecutions.State.CANCELLED, registry.status("example", second, "user").state());
        assertThrows(HttpExecutions.Failure.class, () -> registry.reserve("example", UUID.randomUUID().toString(), "user", path));
    }
}
