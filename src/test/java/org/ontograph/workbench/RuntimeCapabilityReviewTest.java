package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.api.RuntimeCapabilitiesController;
import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.metadata.storage.MetadataMigration;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.metadata.storage.RuntimeCapabilityReview;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅访问本用例创建的回环HTTP替身，不连接用户实例或数据库。
 */
class RuntimeCapabilityReviewTest {
    @TempDir
    Path root;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USER = "review-user", PASSWORD = "test-only-secret";

    @FunctionalInterface
    interface Handler {
        void handle(HttpExchange exchange) throws Exception;
    }

    static final class Node implements AutoCloseable {
        final String instance = UUID.randomUUID().toString();
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final AtomicInteger requests = new AtomicInteger();
        volatile Handler handler;
        volatile String authorization;

        Node() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            handler = exchange -> reply(exchange, 200,
                    body(instance, "READY", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
            server.createContext("/runtime/capabilities", exchange -> {
                requests.incrementAndGet();
                authorization = exchange.getRequestHeaders().getFirst("Authorization");
                try {
                    handler.handle(exchange);
                } catch (Exception ignored) { /* 故意中断或取消的本地测试连接不输出正文与凭据。 */ } finally {
                    exchange.close();
                }
            });
            server.setExecutor(executor);
            server.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        RuntimeCapabilityReview.Target target(String name) {
            return new RuntimeCapabilityReview.Target(name, uri(), instance);
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    static byte[] body(String instance, String state, List<String> readers) throws IOException {
        var node = JSON.createObjectNode();
        node.put("format", 1).put("instanceId", instance).put("clustered", false).putNull("node");
        node.putArray("configuredNodes");
        node.put("state", state);
        node.set("readerCapabilities", JSON.valueToTree(readers));
        return JSON.writeValueAsBytes(node);
    }

    static void reply(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    Path targets(List<RuntimeCapabilityReview.Target> nodes, long total, long request) throws IOException {
        Path path = root.resolve("targets.json");
        Files.write(path, JSON.writeValueAsBytes(new RuntimeCapabilityReview.Specification(1, total, request, nodes)));
        return path;
    }

    private RuntimeCapabilityReview.Report review(Path bundle, Path targets) throws IOException {
        return RuntimeCapabilityReview.review(bundle, targets, USER, PASSWORD);
    }

    @Test
    void review_twoDistinctInstances_bindSnapshotAndCapabilitiesWithoutLeakingCredentials() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var before = DatabaseExpirationTest.files(fixture.result());
        try (var first = new Node(); var second = new Node()) {
            second.handler = exchange -> reply(exchange, 200,
                    body(second.instance, "DRAINING", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY, PASSWORD)));
            Path config = targets(List.of(first.target("a"), second.target("b")), 5000, 2000);
            var report = review(fixture.result(), config);
            assertTrue(report.assessment().passed());
            assertEquals(MetadataSnapshots.inspect(fixture.result()).digest(), report.assessment().snapshotDigest());
            assertEquals(List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY), report.assessment().requiredCapabilities());
            assertEquals(2, report.assessment().nodes().size());
            String expected = "Basic " + Base64.getEncoder().encodeToString(
                    (USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, first.authorization);
            String output = JSON.writeValueAsString(report);
            for (String secret : List.of(USER, PASSWORD, expected, "http://", "127.0.0.1")) {
                assertFalse(output.contains(secret), secret);
            }
        }
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.result()));
    }

    @Test
    void review_weightedSnapshot_requiresExplicitRuntimeSupport() throws Exception {
        var bundle = WeightedPathAssetsTest.exportWeightedSnapshot(root).bundle();
        var cluster = new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);
        var identity = new InstanceIdentity();
        var controller = new RuntimeCapabilitiesController(identity, new WorkAdmission(cluster), cluster);
        try (var node = new Node()) {
            var target = new RuntimeCapabilityReview.Target("a", node.uri(), identity.id());
            var config = targets(List.of(target), 5000, 2000);
            // 用控制器的实际响应验证快照，再模拟只缺加权路径能力的旧节点。
            var current = controller.capabilities().getBody();
            assertNotNull(current);
            node.handler = exchange -> reply(exchange, 200, JSON.writeValueAsBytes(current));
            var accepted = review(bundle, config).assessment();
            assertEquals(List.of(SourceRef.CAPABILITY, WeightedPathAssets.CAPABILITY), accepted.requiredCapabilities());
            assertTrue(accepted.passed(), () -> accepted.nodes().toString());
            assertTrue(accepted.nodes().getFirst().readerCapabilities().containsAll(current.readerCapabilities()));

            var old = current.readerCapabilities().stream()
                    .filter(value -> !WeightedPathAssets.CAPABILITY.equals(value)).toList();
            node.handler = exchange -> reply(exchange, 200, body(identity.id(), "READY", old));
            var rejected = review(bundle, config).assessment();
            assertFalse(rejected.passed());
            assertEquals("UNSUPPORTED_CAPABILITY", rejected.nodes().getFirst().code());
        }
    }

    @Test
    void review_clusterRosterMustIncludeAllConfiguredNodeNames() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var first = new Node(); var second = new Node()) {
            for (var entry : List.of(Map.entry(first, "a"), Map.entry(second, "b"))) {
                var node = entry.getKey();
                var value = (com.fasterxml.jackson.databind.node.ObjectNode)
                        JSON.readTree(body(node.instance, "READY", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
                value.put("clustered", true).put("node", entry.getValue());
                value.set("configuredNodes", JSON.valueToTree(List.of("a", "b")));
                node.handler = exchange -> reply(exchange, 200, JSON.writeValueAsBytes(value));
            }
            var config = targets(List.of(first.target("a"), second.target("b")), 5000, 2000);
            assertTrue(review(fixture.result(), config).assessment().passed());
            config = targets(List.of(first.target("a")), 5000, 2000);
            assertEquals("TOPOLOGY_MISMATCH", review(fixture.result(), config).assessment().nodes().getFirst().code());
        }
    }

    @Test
    void review_changedOrDuplicateInstance_neverCountsOneProcessAsTwoNodes() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var first = new Node(); var second = new Node()) {
            var changed = new RuntimeCapabilityReview.Target("a", first.uri(), UUID.randomUUID().toString());
            var result = review(fixture.result(), targets(List.of(changed), 5000, 2000));
            assertEquals("INSTANCE_CHANGED", result.assessment().nodes().getFirst().code());
            second.handler = exchange -> reply(exchange, 200,
                    body(first.instance, "READY", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
            result = review(fixture.result(), targets(List.of(first.target("a"), second.target("b")), 5000, 2000));
            assertFalse(result.assessment().passed());
            assertEquals("DUPLICATE_INSTANCE", result.assessment().nodes().getLast().code());
        }
    }

    @Test
    void review_missingReaderStoppingOrMalformedResponse_failsClosed() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            Path config = targets(List.of(node.target("a")), 5000, 2000);
            for (var sample : List.of(
                    Map.entry(body(node.instance, "READY", List.of()), "UNSUPPORTED_CAPABILITY"),
                    Map.entry(body(node.instance, "STOPPING", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)),
                            "STATE_NOT_READY"),
                    Map.entry(body(node.instance, PASSWORD, List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)),
                            "INVALID_RESPONSE"),
                    Map.entry("{\"password\":\"test-only-secret\"}".getBytes(StandardCharsets.UTF_8),
                            "INVALID_RESPONSE"),
                    Map.entry("[]".getBytes(StandardCharsets.UTF_8), "INVALID_RESPONSE"))) {
                node.handler = exchange -> reply(exchange, 200, sample.getKey());
                var report = review(fixture.result(), config);
                assertFalse(report.assessment().passed());
                assertEquals(sample.getValue(), report.assessment().nodes().getFirst().code());
                assertFalse(JSON.writeValueAsString(report).contains(PASSWORD));
            }
            var hugeFormat = (com.fasterxml.jackson.databind.node.ObjectNode)
                    JSON.readTree(body(node.instance, "READY", List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
            hugeFormat.put("format", 4294967297L);
            node.handler = exchange -> reply(exchange, 200, JSON.writeValueAsBytes(hugeFormat));
            assertEquals("INVALID_RESPONSE", review(fixture.result(), config).assessment().nodes().getFirst().code());
        }
    }

    @Test
    void review_redirectAndOldOrUnauthorizedEndpoint_neverFollowsOrRetries() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node(); var redirected = new Node()) {
            Path config = targets(List.of(node.target("a")), 5000, 2000);
            for (int status : new int[]{302, 401, 404}) {
                node.handler = exchange -> {
                    exchange.getResponseHeaders().set("Location",
                            redirected.uri().resolve("/runtime/capabilities").toString());
                    reply(exchange, status, "{}".getBytes(StandardCharsets.UTF_8));
                };
                var report = review(fixture.result(), config);
                assertEquals("HTTP_" + status, report.assessment().nodes().getFirst().code());
            }
            assertEquals(3, node.requests.get());
            assertEquals(0, redirected.requests.get());
        }
    }

    @Test
    void review_responseSizeIsBoundedBeforeFullBuffering() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            node.handler = exchange -> reply(exchange, 200, new byte[65537]);
            var report = review(fixture.result(), targets(List.of(node.target("a")), 5000, 2000));
            assertFalse(report.assessment().passed());
            assertEquals("RESPONSE_TOO_LARGE", report.assessment().nodes().getFirst().code());
        }
    }

    @Test
    void review_slowStreamingBody_obeysWholeResponseDeadline() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            node.handler = exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 60; i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    Thread.sleep(50);
                }
            };
            long started = System.nanoTime();
            var report = review(fixture.result(), targets(List.of(node.target("a")), 5000, 200));
            assertEquals("TIMEOUT", report.assessment().nodes().getFirst().code());
            assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(2));
        }
    }

    @Test
    void review_overallBudget_skipsRemainingTargetsInsteadOfStartingMoreRequests() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var first = new Node(); var second = new Node()) {
            first.handler = exchange -> Thread.sleep(2000);
            var report = review(fixture.result(), targets(List.of(first.target("a"), second.target("b")), 1000, 2000));
            assertFalse(report.assessment().passed());
            assertEquals("TIME_BUDGET_EXHAUSTED", report.assessment().nodes().getLast().code());
            assertEquals(0, second.requests.get());
        }
    }

    @Test
    void review_invalidConfigOrCredentials_isRejectedBeforeNetworkWork() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            Path config = targets(List.of(node.target("a")), 5000, 2000);
            assertThrows(IllegalArgumentException.class,
                    () -> RuntimeCapabilityReview.review(fixture.result(), config, USER, ""));
            for (String invalid : List.of("null", "{}", "x".repeat(65537),
                    "{\"format\":1,\"timeoutMs\":5000,\"requestTimeoutMs\":2000,\"nodes\":[]}")) {
                Files.writeString(config, invalid);
                assertThrows(IOException.class, () -> review(fixture.result(), config));
            }
            assertThrows(IllegalArgumentException.class, () -> new RuntimeCapabilityReview.Specification(1, 5000, 2000,
                    List.of(node.target("a"), node.target("b"))));
            assertThrows(IllegalArgumentException.class, () -> new RuntimeCapabilityReview.Target("a",
                    URI.create("http://user:secret@127.0.0.1:1234"), node.instance));
            assertEquals(0, node.requests.get());
        }
    }

    @Test
    void review_badBundle_isRejectedBeforeNetworkWork() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            Path config = targets(List.of(node.target("a")), 5000, 2000);
            Files.writeString(fixture.result().resolve("manifest.json"), "{}");
            assertThrows(IOException.class, () -> review(fixture.result(), config));
            assertEquals(0, node.requests.get());
        }
    }

    @Test
    void cli_failedReview_printsStructuredReportAndReturnsFailure() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        try (var node = new Node()) {
            node.handler = exchange -> reply(exchange, 404, "{}".getBytes(StandardCharsets.UTF_8));
            Path config = targets(List.of(node.target("a")), 5000, 2000);
            var bytes = new ByteArrayOutputStream();
            var previous = System.out;
            try (var output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
                System.setOut(output);
                assertThrows(IllegalStateException.class, () -> MetadataMigration.main(
                        new String[]{"runtime-review", fixture.result().toString(), config.toString()}));
            } finally {
                System.setOut(previous);
            }
            String text = bytes.toString(StandardCharsets.UTF_8);
            var response = JSON.readTree(text.substring("METADATA_MIGRATION ".length()));
            assertFalse(response.get("assessment").get("passed").booleanValue());
            assertEquals("HTTP_404", response.get("assessment").get("nodes").get(0).get("code").textValue());
        }
    }
}
