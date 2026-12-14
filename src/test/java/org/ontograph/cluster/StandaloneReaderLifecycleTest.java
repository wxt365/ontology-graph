package org.ontograph.cluster;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.ontograph.GraphServer;
import org.ontograph.metadata.storage.ReaderAdmissionFixture;
import org.ontograph.metadata.storage.MetadataStorage;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StandaloneReaderLifecycleTest {
    final ReaderAdmissionFixture fixture;
    final MetadataStorage storage;

    StandaloneReaderLifecycleTest() throws Exception {
        fixture = new ReaderAdmissionFixture();
        storage = fixture.storage;
    }

    WorkAdmission admission() {
        return new WorkAdmission(WorkAdmissionTest.disabled(), storage);
    }

    static ApplicationReadyEvent ready(boolean local) {
        var context = mock(ConfigurableApplicationContext.class);
        when(context.containsLocalBean("standaloneReaderLifecycle")).thenReturn(local);
        return new ApplicationReadyEvent(new SpringApplication(GraphServer.class), new String[0], context, Duration.ZERO);
    }

    StandaloneReaderLifecycle lifecycle(WorkAdmission gate) {
        // 单元用较长间隔避免调度干扰可控时序；真实周期由数据库测试覆盖。
        return new StandaloneReaderLifecycle(WorkAdmissionTest.disabled(), storage,
                new ReaderAdmissionProperties(10000, 30000), gate, null);
    }

    @Test
    void check_sharedStartupFailureAndRepair_preserveDrain() throws Exception {
        var gate = admission();
        var lifecycle = lifecycle(gate);
        try {
            assertEquals(WorkAdmission.State.STARTING, gate.state());
            assertFalse(gate.accepting());
            fixture.failing.set(true);
            lifecycle.ready(ready(true));
            assertEquals(WorkAdmission.State.UNAVAILABLE, gate.state());
            fixture.failing.set(false);
            lifecycle.check();
            assertTrue(gate.accepting());
            gate.drain();
            lifecycle.check();
            assertEquals(WorkAdmission.State.DRAINING, gate.state());
            fixture.failing.set(true);
            lifecycle.check();
            assertEquals(WorkAdmission.State.DRAINING, gate.state());
        } finally {
            lifecycle.close();
        }
        lifecycle.ready(ready(true));
        lifecycle.check();
        assertEquals(WorkAdmission.State.STOPPING, gate.state());
    }

    @Test
    void ready_nonLocalContextDoesNotStart_andDuplicateEventDoesNotRepeatCheck() throws Exception {
        var gate = admission();
        var lifecycle = lifecycle(gate);
        try {
            lifecycle.ready(ready(false));
            assertEquals(0, fixture.reads.get());
            assertFalse(gate.accepting());
            lifecycle.ready(ready(true));
            lifecycle.ready(ready(true));
            assertEquals(1, fixture.reads.get());
            assertTrue(gate.accepting());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    void ready_clusterDoesNotStartStandaloneMonitor() {
        var cluster = new ClusterProperties(true, "a", java.util.Map.of(
                "a", java.net.URI.create("http://127.0.0.1:18080"),
                "b", java.net.URI.create("http://127.0.0.1:18081")), 1000, 15000, 3600000, 60000, 60000, 8);
        var clusteredGate = new WorkAdmission(cluster, storage);
        var lifecycle = new StandaloneReaderLifecycle(cluster, storage, new ReaderAdmissionProperties(1000, 15000), clusteredGate, null);
        lifecycle.ready(ready(true));
        lifecycle.check();
        lifecycle.close();
        assertEquals(0, fixture.reads.get());
        assertFalse(lifecycle.enabled());
        assertEquals(WorkAdmission.State.STARTING, clusteredGate.state());
    }

    @Test
    void lease_sharedNodeUsesBothClocks_andLateResultCannotExtendLease() {
        var gate = admission();
        gate.readerVerifiedAt(100, System.nanoTime() - TimeUnit.SECONDS.toNanos(1), System.currentTimeMillis());
        assertFalse(gate.accepting());
        gate.readerVerifiedAt(100, System.nanoTime(), System.currentTimeMillis() - 1000);
        assertFalse(gate.accepting());
        gate.readerVerifiedAt(15000, System.nanoTime(), System.currentTimeMillis());
        assertTrue(gate.accepting());
        gate.stop();
        gate.readerVerifiedAt(15000, System.nanoTime(), System.currentTimeMillis());
        assertEquals(WorkAdmission.State.STOPPING, gate.state());
    }

    @Test
    void close_pendingDatabaseReadDoesNotBlockOrRevive_andChecksNeverOverlap() throws Exception {
        var gate = admission();
        var lifecycle = lifecycle(gate);
        var entered = fixture.entered;
        var release = fixture.release;
        fixture.blocking.set(true);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var starting = worker.submit(() -> lifecycle.ready(ready(true)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                lifecycle.check();
                assertEquals(1, fixture.reads.get());
                assertTimeoutPreemptively(Duration.ofSeconds(1), lifecycle::close);
            } finally {
                release.countDown();
            }
            starting.get(5, TimeUnit.SECONDS);
            assertEquals(WorkAdmission.State.STOPPING, gate.state());
            assertFalse(gate.accepting());
        } finally {
            lifecycle.close();
        }
    }

    @Test
    void properties_invalidBudgetsAreRejected_andBindingDefaultsAreBounded() {
        for (long[] values : new long[][]{{99, 15000}, {10001, 120000}, {1000, 2999}, {1000, 120001},
                {Long.MAX_VALUE, Long.MAX_VALUE}, {100, 0}})
            assertThrows(IllegalArgumentException.class, () -> new ReaderAdmissionProperties(values[0], values[1]));
        assertDoesNotThrow(() -> new ReaderAdmissionProperties(100, 300));
        assertDoesNotThrow(() -> new ReaderAdmissionProperties(10000, 120000));
    }
}
