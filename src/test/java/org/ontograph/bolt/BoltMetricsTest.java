package org.ontograph.bolt;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class BoltMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    private static double gauge(SimpleMeterRegistry registry, String suffix) {
        return registry.get("ontograph.bolt." + suffix).gauge().value();
    }

    @Test
    void connection_duplicateAuthenticationAndClose_keepAccurateAdmissionAndUnauthenticatedCounts() {
        {
            var metrics = new BoltMetrics(registry);
            var a = metrics.connection();
            var b = metrics.connection();
            assertEquals(2, gauge(registry, "connections.active"));
            assertEquals(2, gauge(registry, "connections.unauthenticated"));
            a.authenticate();
            a.authenticate();
            assertEquals(1, gauge(registry, "connections.unauthenticated"));
            assertTrue(a.close());
            assertFalse(a.close());
            b.close();
            b.authenticate();
            assertEquals(0, gauge(registry, "connections.active"));
            assertEquals(0, gauge(registry, "connections.unauthenticated"));
            metrics.rejectConnection();
            assertEquals(1, registry.get("ontograph.bolt.connections.rejected").counter().count());
            assertEquals(2, registry.get("ontograph.bolt.connections.admitted").counter().count());
        }
    }

    @Test
    void results_failedEncodingPartialPullAndDiscard_releaseEachReservationExactlyOnce() {
        {
            var metrics = new BoltMetrics(registry);
            var failed = metrics.reserve();
            assertEquals(1, gauge(registry, "results.reserved"));
            assertEquals(0, gauge(registry, "results.buffered"));
            failed.close();
            failed.activate(100);
            assertEquals(0, gauge(registry, "rows.buffered"));
            var result = metrics.reserve();
            result.activate(5);
            result.consumed();
            result.consumed();
            assertEquals(1, gauge(registry, "results.reserved"));
            assertEquals(1, gauge(registry, "results.buffered"));
            assertEquals(3, gauge(registry, "rows.buffered"));
            result.close();
            result.close();
            result.consumed();
            assertEquals(0, gauge(registry, "results.reserved"));
            assertEquals(0, gauge(registry, "results.buffered"));
            assertEquals(0, gauge(registry, "rows.buffered"));
            metrics.rejectResult();
            assertEquals(1, registry.get("ontograph.bolt.results.rejected").counter().count());
        }
    }

    @Test
    void results_concurrentConsumptionAndClose_doNotProduceNegativeOrLeakedCounts() throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var metrics = new BoltMetrics(registry);
            var result = metrics.reserve();
            result.activate(500);
            var start = new CountDownLatch(1);
            var consume = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 500; i++) result.consumed();
                return null;
            });
            var close = executor.submit(() -> {
                start.await();
                result.close();
                return null;
            });
            start.countDown();
            consume.get(5, TimeUnit.SECONDS);
            close.get(5, TimeUnit.SECONDS);
            assertEquals(0, gauge(registry, "results.reserved"));
            assertEquals(0, gauge(registry, "results.buffered"));
            assertEquals(0, gauge(registry, "rows.buffered"));
        }
    }
}
