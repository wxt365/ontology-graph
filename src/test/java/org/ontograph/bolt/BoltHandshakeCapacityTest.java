package org.ontograph.bolt;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.TransientException;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoltHandshakeCapacityTest {
    @ParameterizedTest
    @ValueSource(ints = {8, 33})
    void hello_workerCapacityRejectsAndReclaimsUnauthenticatedConnections(int attempts) throws Exception {
        var service = mock(GraphService.class);
        var schema = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(schema));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(service.query(eq(schema), anyString(), anyMap(), any(QueryCancellation.class), anyString())).thenAnswer(call -> {
            if (call.<String>getArgument(1).equals("blocked")) {
                entered.countDown();
                assertTrue(release.await(15, TimeUnit.SECONDS), "受控查询未按时释放");
            }
            return new GraphService.Result(1, List.of("n"), List.of(List.of(1L)), false);
        });
        var properties = new BoltProperties();
        properties.setPort(0);
        properties.setDefaultGraph("modern");
        properties.setWorkerThreads(1);
        var config = Config.builder().withMaxTransactionRetryTime(0, TimeUnit.MILLISECONDS)
                .withConnectionTimeout(2, TimeUnit.SECONDS)
                .withConnectionAcquisitionTimeout(2, TimeUnit.SECONDS).build();
        var registry = new SimpleMeterRegistry();
        try {
            var server = new BoltServer(service, properties, new BoltMetrics(registry));
            server.start();
            var address = "bolt://127.0.0.1:" + server.port();
            try {
                try (var first = GraphDatabase.driver(address, AuthTokens.none(), config);
                     var executor = Executors.newSingleThreadExecutor()) {
                    first.verifyConnectivity();
                    var query = executor.submit(() -> {
                        try (var session = first.session(SessionConfig.forDatabase("modern"))) {
                            return session.run("blocked").single().get("n").asLong();
                        }
                    });
                    try {
                        assertTrue(entered.await(5, TimeUnit.SECONDS));
                        for (int index = 0; index < attempts; index++) {
                            // 不预先认证：工作线程被占用时，拒绝必须发生在HELLO调度阶段。
                            try (var next = GraphDatabase.driver(address, AuthTokens.none(), config)) {
                                var failure = assertThrows(TransientException.class, next::verifyConnectivity);
                                assertEquals("Neo.TransientError.Request.NoThreadsAvailable", failure.code());
                            }
                        }
                        awaitGauge(registry, "connections.unauthenticated", 0);
                        awaitGauge(registry, "connections.active", 1);
                    } finally {
                        release.countDown();
                    }
                    assertEquals(1L, query.get(5, TimeUnit.SECONDS));
                }
                // 超过连接上限的连续拒绝后，新请求仍可成功；失败握手不重放业务查询。
                try (var recovered = GraphDatabase.driver(address, AuthTokens.none(), config);
                     var session = recovered.session(SessionConfig.forDatabase("modern"))) {
                    assertEquals(1L, session.run("recovered").single().get("n").asLong());
                }
                verify(service, times(1)).query(eq(schema), eq("blocked"), anyMap(), any(QueryCancellation.class), anyString());
                verify(service, times(1)).query(eq(schema), eq("recovered"), anyMap(), any(QueryCancellation.class), anyString());
                // 必须在服务仍运行时回收，避免stop掩盖运行期间的连接额度泄漏。
                for (var metric : List.of("connections.active", "connections.unauthenticated",
                        "results.reserved", "results.buffered", "rows.buffered")) {
                    awaitGauge(registry, metric, 0);
                }
            } finally {
                release.countDown();
                server.stop();
            }
        } finally {
            registry.close();
        }
    }

    private static void awaitGauge(SimpleMeterRegistry registry, String name, double expected) throws Exception {
        var gauge = registry.get("ontograph.bolt." + name).gauge();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (gauge.value() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, gauge.value(), name + "未回收到预期值");
    }
}
