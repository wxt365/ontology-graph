package org.ontograph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.exceptions.TransientException;
import org.ontograph.bolt.RawBoltClient;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式启用的持续负载验收；被测服务是独立 JVM 中的可执行 jar，资源采样不混入测试客户端。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_SOAK_TESTS", matches = "true")
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class SustainedLoadTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BUSY = "Neo.TransientError.General.DatabaseUnavailable";
    private static final QueryCase[] QUERIES = {
            new QueryCase("friends", "MATCH (:person {name:$name})-[:knows]->(n:person) RETURN n.name AS friend ORDER BY n.name", Map.of("name", "marko")),
            // 从原边的目标端发起无向查询，持续覆盖正反分支归一化后的原生等值连接。
            new QueryCase("undirected", "MATCH (:person {name:$name})-[:knows]-(n:person) RETURN n.name AS friend ORDER BY n.name", Map.of("name", "vadas")),
            new QueryCase("graph", "MATCH p=(a:person {name:$name})-[r:knows]->(b:person) RETURN a,r,b,p ORDER BY b.name", Map.of("name", "marko")),
            new QueryCase("count", "MATCH (n:person) RETURN count(n) AS total", Map.of()),
            new QueryCase("distance", "MATCH (a:person {name:$from}), (b:person {name:$to}), p=shortestPath((a)-[:knows*]-(b)) RETURN length(p) AS distance", Map.of("from", "vadas", "to", "josh")),
            new QueryCase("invalid", "CREATE (n)", Map.of()),
            new QueryCase("partial", "MATCH (n:person) RETURN n.name AS name ORDER BY n.name", Map.of())
    };

    @Test
    void mixedProtocols_reuseConnectionsRecoverAndDrainWithinResourceBudgets() throws Exception {
        int seconds = setting("GRAPH_SOAK_SECONDS", 600, 10, 86400);
        int clients = setting("GRAPH_SOAK_CLIENTS", 8, 2, 32);
        int pauseMs = setting("GRAPH_SOAK_PAUSE_MS", 100, 0, 5000);
        var directory = Path.of("target", "soak", Instant.now().toString().replace(':', '-') + "-" + UUID.randomUUID());
        Files.createDirectories(directory);
        var report = new LinkedHashMap<String, Object>();
        report.put("startedAt", Instant.now().toString());
        report.put("status", "RUNNING");
        report.put("configuration", Map.of("seconds", seconds, "clients", clients, "pauseMs", pauseMs,
                "heapMaxMiB", 512, "directMemoryMaxMiB", 128, "hikariMaxLifetimeMs", 60000,
                "driverMaxLifetimeSeconds", 45, "querySlots", 8, "poolSize", 8));
        var stats = new Stats();
        var samples = new ArrayList<Map<String, Object>>();
        report.put("samples", samples);
        try (var fixture = new Fixture(directory)) {
            report.put("jarSha256", HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(fixture.jar))));
            report.put("runtime", Map.of("java", System.getProperty("java.version"), "driver", "5.28.5"));
            fixture.publish();
            fixture.ready();
            var initial = fixture.sample(0);
            samples.add(initial);
            long started = System.nanoTime();
            long until = started + TimeUnit.SECONDS.toNanos(seconds);
            var failed = new AtomicReference<Throwable>();
            var gate = new CountDownLatch(1);
            var ready = new CountDownLatch(clients);
            var workers = Executors.newFixedThreadPool(clients);
            var futures = new ArrayList<Future<?>>();
            try {
                for (int index = 0; index < clients; index++) {
                    int worker = index;
                    futures.add(workers.submit(() -> {
                        try (var session = worker % 2 == 0 ? null : fixture.driver.session(
                                SessionConfig.builder().withDatabase("modern").withFetchSize(1).build())) {
                            ready.countDown();
                            gate.await();
                            int iteration = worker;
                            while (System.nanoTime() < until && failed.get() == null) {
                                var query = QUERIES[iteration % QUERIES.length];
                                String protocol = session == null ? "rest" : "bolt";
                                long operation = System.nanoTime();
                                String outcome = query.name.equals("invalid") ? "invalid" : "success";
                                try {
                                    if (session == null) fixture.rest(query);
                                    else fixture.bolt(session, query);
                                } catch (Overloaded expected) {
                                    outcome = "busy";
                                }
                                stats.record(protocol + "." + query.name, outcome, System.nanoTime() - operation);
                                if (session != null && iteration % 20 == worker % 20) {
                                    try {
                                        fixture.control(iteration % 40 < 20);
                                        stats.controls.incrementAndGet();
                                    } catch (Overloaded expected) {
                                        stats.controlBusy.incrementAndGet();
                                    }
                                }
                                iteration++;
                                if (pauseMs > 0) Thread.sleep(pauseMs);
                            }
                        } catch (Throwable error) {
                            failed.compareAndSet(null, error);
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS), "负载客户端未初始化");
                gate.countDown();
                do {
                    if (failed.get() != null) throw new AssertionError("并发客户端失败", failed.get());
                    if (!fixture.process.isAlive()) fail("被测 JVM 提前退出");
                    fixture.ready();
                    long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
                    samples.add(fixture.sample(elapsed));
                    System.out.println("SOAK elapsedSeconds=" + elapsed + " operations=" + stats.operations.get()
                            + " busy=" + stats.busy.get() + " controls=" + stats.controls.get());
                    if (System.nanoTime() < until) Thread.sleep(Math.min(10000,
                            Math.max(1, TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime()))));
                } while (System.nanoTime() < until);
                for (var future : futures) future.get(15, TimeUnit.SECONDS);
                if (failed.get() != null) throw new AssertionError("并发客户端失败", failed.get());
            } finally {
                gate.countDown();
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(15, TimeUnit.SECONDS));
            }
            double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;
            fixture.driver.close();
            fixture.driver = null;
            // 等待关闭回调和 HTTP 空闲连接收敛；不强制 GC，不把堆瞬时增长直接解释为泄漏。
            Thread.sleep(1000);
            var drained = fixture.sample((long) elapsed);
            samples.add(drained);
            assertEquals(0.0, number(drained, "queryInflight"));
            assertEquals(0.0, number(drained, "poolActive"));
            assertEquals(0.0, number(drained, "poolPending"));
            fixture.ready();
            var baseline = samples.stream().filter(sample -> number(sample, "elapsedSeconds") >= Math.min(60, seconds / 2))
                    .findFirst().orElse(initial);
            assertTrue(number(drained, "openFiles") <= number(baseline, "openFiles") + 16, "空闲后文件描述符未收敛");
            assertTrue(number(drained, "liveThreads") <= number(baseline, "liveThreads") + 16, "空闲后线程数持续增加");
            if (seconds >= 90)
                assertTrue(number(drained, "poolCreated") > number(baseline, "poolCreated"), "未观察到连接轮换");
            assertTrue(stats.operations.get() >= clients * 2L, "实际负载不足");
            assertTrue(stats.controls.get() > 0, "未执行 RESET/断连控制场景");
            for (String protocol : List.of("rest", "bolt")) {
                for (var query : QUERIES) {
                    String key = protocol + "." + query.name + (query.name.equals("invalid") ? ".invalid" : ".success");
                    assertTrue(stats.outcomes.containsKey(key) && stats.outcomes.get(key).get() > 0, "未覆盖查询场景：" + key);
                }
            }
            assertTrue(stats.busy.get() <= stats.operations.get() / 10, "超过 10% 的逻辑请求被额度拒绝");
            report.put("elapsedSeconds", elapsed);
            report.put("logicalOperationsPerSecond", stats.operations.get() / elapsed);
            report.put("client", stats.summary());
            report.put("drained", drained);
            report.put("baseline", baseline);
            fixture.stop();
            String log = Files.readString(fixture.log);
            for (String forbidden : List.of("AssertionError", "OutOfMemoryError", "LEAK:", "Failed to publish",
                    "reached at the tail of the pipeline", "Failed to submit a listener notification task"))
                assertFalse(log.contains(forbidden), "被测 JVM 存在异步错误：" + forbidden);
            assertTrue(log.contains("Bolt server has been shut down"));
            assertTrue(log.contains("ontograph-doris - Shutdown completed"));
            report.put("status", "PASS");
        } catch (Throwable error) {
            report.put("status", "FAIL");
            // 不把 JDBC 地址、凭据或服务端异常原文写入可分享的报告。
            report.put("failureType", error.getClass().getName());
            throw error;
        } finally {
            report.put("finishedAt", Instant.now().toString());
            report.put("client", stats.summary());
            JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("report.json").toFile(), report);
            System.out.println("SOAK report=" + directory.resolve("report.json").toAbsolutePath());
        }
    }

    private record QueryCase(String name, String cypher, Map<String, Object> parameters) {
    }

    private static final class Overloaded extends RuntimeException {
    }

    private static int setting(String name, int fallback, int min, int max) {
        int value = Integer.parseInt(System.getenv().getOrDefault(name, Integer.toString(fallback)));
        if (value < min || value > max) throw new IllegalArgumentException(name + " 超出测试允许范围");
        return value;
    }

    private static double number(Map<String, Object> sample, String key) {
        return ((Number) sample.get(key)).doubleValue();
    }

    private static final class Stats {
        private final AtomicLong operations = new AtomicLong();
        private final AtomicLong busy = new AtomicLong();
        private final AtomicLong controls = new AtomicLong();
        private final AtomicLong controlBusy = new AtomicLong();
        private final ConcurrentHashMap<String, AtomicLong> outcomes = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Histogram> latencies = new ConcurrentHashMap<>();

        void record(String name, String outcome, long nanos) {
            operations.incrementAndGet();
            if (outcome.equals("busy")) busy.incrementAndGet();
            outcomes.computeIfAbsent(name + "." + outcome, key -> new AtomicLong()).incrementAndGet();
            latencies.computeIfAbsent(name, key -> new Histogram()).add(nanos);
        }

        Map<String, Object> summary() {
            var counts = new TreeMap<String, Long>();
            outcomes.forEach((key, value) -> counts.put(key, value.get()));
            var times = new TreeMap<String, Object>();
            latencies.forEach((key, value) -> times.put(key, value.summary()));
            return Map.of("operations", operations.get(), "busy", busy.get(), "rawControls", controls.get(),
                    "rawControlBusy", controlBusy.get(), "outcomes", counts, "latencies", times);
        }
    }

    /**
     * 固定 10 毫秒桶，最后一桶表示 20 秒及以上；长期运行不逐条保留延迟样本。
     */
    private static final class Histogram {
        private final AtomicLongArray buckets = new AtomicLongArray(2001);
        private final AtomicLong count = new AtomicLong();
        private final AtomicLong total = new AtomicLong();

        void add(long nanos) {
            int bucket = (int) Math.min(2000, (nanos + 9_999_999) / 10_000_000);
            buckets.incrementAndGet(bucket);
            count.incrementAndGet();
            total.addAndGet(nanos);
        }

        long percentile(double quantile) {
            long needed = Math.max(1, (long) Math.ceil(count.get() * quantile));
            long seen = 0;
            for (int i = 0; i < buckets.length(); i++) if ((seen += buckets.get(i)) >= needed) return i * 10L;
            return 20000;
        }

        Map<String, Object> summary() {
            return Map.of("count", count.get(), "meanMs", count.get() == 0 ? 0 : total.get() / 1_000_000.0 / count.get(),
                    "p50MsBucketUpper", percentile(.5), "p95MsBucketUpper", percentile(.95), "p99MsBucketUpper", percentile(.99));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Path jar = Path.of("target/doris-graph-0.1.0-SNAPSHOT.jar").toAbsolutePath();
        private final String database = "graph_soak_" + UUID.randomUUID().toString().replace("-", "");
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final Path directory;
        private final Path log;
        private Connection setup;
        private Process process;
        private Driver driver;
        private int apiPort, managementPort, boltPort;

        Fixture(Path directory) throws Exception {
            this.directory = directory;
            log = directory.resolve("server.log");
            try {
                assertTrue(Files.isRegularFile(jar), "先执行 mvn package 构建被测产物");
                String base = System.getenv("DORIS_TEST_URL");
                setup = DriverManager.getConnection(base, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
                try (var statement = setup.createStatement()) {
                    statement.execute("CREATE DATABASE " + database);
                    statement.execute("USE " + database);
                    for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                        if (!sql.isBlank()) statement.execute(sql);
                }
                var uri = URI.create(base.substring("jdbc:".length()));
                String url = "jdbc:mysql://" + uri.getRawAuthority() + "/" + database
                        + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
                var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Xms128m", "-Xmx512m", "-XX:MaxDirectMemorySize=128m", "-Dio.netty.leakDetection.level=paranoid",
                        "-jar", jar.toString(), "--spring.datasource.hikari.maximum-pool-size=8",
                        "--spring.datasource.hikari.minimum-idle=1", "--spring.datasource.hikari.max-lifetime=60000",
                        "--graph.max-concurrent-queries=8", "--graph.bolt.worker-threads=8", "--graph.bolt.max-buffered-results=8");
                builder.environment().putAll(Map.of("GRAPH_JDBC_URL", url, "GRAPH_HTTP_PORT", "0", "GRAPH_MANAGEMENT_PORT", "0",
                        "GRAPH_BOLT_PORT", "0", "GRAPH_BOLT_USER", "", "GRAPH_BOLT_PASSWORD", "", "GRAPH_BOLT_DEFAULT_GRAPH", "modern",
                        "GRAPH_STATE_DIR", directory.resolve("schemas").toAbsolutePath().toString(), "LOGGING_LEVEL_ROOT", "INFO"));
                process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                while (true) {
                    String text = Files.readString(log);
                    var ports = Pattern.compile("Tomcat started on port (\\d+)").matcher(text).results().toList();
                    var bolt = Pattern.compile("官方 Bolt 5.0 监听 127\\.0\\.0\\.1:(\\d+)").matcher(text);
                    if (ports.size() == 2 && bolt.find()) {
                        apiPort = Integer.parseInt(ports.get(0).group(1));
                        managementPort = Integer.parseInt(ports.get(1).group(1));
                        boltPort = Integer.parseInt(bolt.group(1));
                        break;
                    }
                    assertTrue(process.isAlive() && System.nanoTime() < deadline, "独立服务未在期限内启动，见 server.log");
                    Thread.sleep(50);
                }
                driver = GraphDatabase.driver("bolt://127.0.0.1:" + boltPort, AuthTokens.none(), Config.builder()
                        .withMaxConnectionPoolSize(8).withMaxConnectionLifetime(45, TimeUnit.SECONDS)
                        .withConnectionAcquisitionTimeout(5, TimeUnit.SECONDS).withConnectionTimeout(3, TimeUnit.SECONDS).build());
                driver.verifyConnectivity();
            } catch (Throwable failure) {
                try {
                    close();
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        void publish() throws Exception {
            var response = request(apiPort, "PUT", "/graphs/modern/schema?expectedVersion=0", Files.readString(Path.of("examples/modern/schema.json")).replace("graph_demo", database));
            assertEquals(200, response.statusCode());
            assertEquals(1, JSON.readTree(response.body()).get("version").asInt());
        }

        void ready() throws Exception {
            for (String name : List.of("liveness", "readiness")) {
                var response = request(managementPort, "GET", "/actuator/health/" + name, "");
                assertEquals(200, response.statusCode(), "负载中健康检查失败：" + name);
            }
        }

        HttpResponse<String> request(int port, String method, String path, String body) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        void rest(QueryCase query) throws Exception {
            var response = request(apiPort, "POST", "/graphs/modern/query", JSON.writeValueAsString(
                    Map.of("cypher", query.cypher, "parameters", query.parameters)));
            JsonNode body = JSON.readTree(response.body());
            if (response.statusCode() == 503 && body.path("code").asText().equals("QUERY_BUSY")) throw new Overloaded();
            if (query.name.equals("invalid")) {
                assertEquals(400, response.statusCode());
                assertEquals("INVALID_QUERY", body.get("code").asText());
                return;
            }
            assertEquals(200, response.statusCode());
            assertEquals(1, body.get("version").asInt());
            assertFalse(body.get("truncated").asBoolean());
            var rows = body.get("rows");
            switch (query.name) {
                case "friends" -> assertEquals(JSON.readTree("[[\"josh\"],[\"vadas\"]]"), rows);
                case "undirected" -> assertEquals(JSON.readTree("[[\"marko\"]]"), rows);
                case "count" -> assertEquals(4, rows.get(0).get(0).asInt());
                case "distance" -> assertEquals(2, rows.get(0).get(0).asInt());
                case "partial" -> assertEquals(JSON.readTree("[[\"josh\"],[\"marko\"],[\"peter\"],[\"vadas\"]]"), rows);
                case "graph" -> {
                    assertEquals(2, rows.size());
                    var row = rows.get(0);
                    assertEquals("marko", row.get(0).path("properties").path("name").asText());
                    assertEquals("josh", row.get(2).path("properties").path("name").asText());
                    assertEquals(row.get(0).get("elementId"), row.get(1).get("source"));
                    assertEquals(row.get(2).get("elementId"), row.get(1).get("target"));
                    assertEquals(2, row.get(3).get("vertices").size());
                }
                default -> fail("未知查询用例");
            }
        }

        void bolt(Session session, QueryCase query) {
            try {
                if (query.name.equals("invalid")) {
                    try {
                        session.run(query.cypher).consume();
                        fail("写入语句未被拒绝");
                    } catch (ClientException error) {
                        assertEquals("Neo.ClientError.Statement.ArgumentError", error.code());
                    }
                    return;
                }
                var result = session.run(query.cypher, query.parameters);
                if (query.name.equals("partial")) {
                    assertEquals("josh", result.next().get(0).asString());
                    result.consume();
                    return;
                }
                var rows = result.list();
                switch (query.name) {
                    case "friends" ->
                            assertEquals(List.of("josh", "vadas"), rows.stream().map(row -> row.get(0).asString()).toList());
                    case "undirected" ->
                            assertEquals(List.of("marko"), rows.stream().map(row -> row.get(0).asString()).toList());
                    case "count" -> assertEquals(4, rows.getFirst().get(0).asInt());
                    case "distance" -> assertEquals(2, rows.getFirst().get(0).asInt());
                    case "graph" -> {
                        assertEquals(2, rows.size());
                        var row = rows.getFirst();
                        var a = row.get("a").asNode();
                        var b = row.get("b").asNode();
                        var edge = row.get("r").asRelationship();
                        var path = row.get("p").asPath();
                        assertEquals("marko", a.get("name").asString());
                        assertEquals("josh", b.get("name").asString());
                        assertEquals(a.elementId(), edge.startNodeElementId());
                        assertEquals(b.elementId(), edge.endNodeElementId());
                        assertEquals(1, path.length());
                        assertEquals(a.elementId(), path.start().elementId());
                    }
                    default -> fail("未知查询用例");
                }
            } catch (TransientException error) {
                if (BUSY.equals(error.code())) throw new Overloaded();
                throw error;
            }
        }

        void control(boolean reset) throws Exception {
            try (var raw = new RawBoltClient(boltPort)) {
                raw.run("MATCH (n:person) RETURN n.name");
                success(raw);
                if (reset) {
                    raw.reset();
                    success(raw);
                    raw.run("MATCH (n:person) RETURN count(n)");
                    success(raw);
                    raw.pull();
                    assertEquals(0x71, raw.receive());
                    success(raw);
                }
                // 非 RESET 分支直接关闭有未消费结果的连接，不用驱动的优雅 DISCARD 替代断连。
            }
        }

        private void success(RawBoltClient raw) throws Exception {
            int signature = raw.receive();
            if (signature == 0x7F && BUSY.equals(raw.lastFailureCode())) throw new Overloaded();
            assertEquals(0x70, signature, "原始 Bolt 请求失败，code=" + raw.lastFailureCode());
        }

        Map<String, Object> sample(long seconds) throws Exception {
            var response = request(managementPort, "GET", "/actuator/prometheus", "");
            assertEquals(200, response.statusCode());
            String scrape = response.body();
            return Map.ofEntries(Map.entry("elapsedSeconds", seconds),
                    Map.entry("heapUsedBytes", metric(scrape, "jvm_memory_used_bytes", "area=\"heap\"")),
                    Map.entry("directBufferBytes", metric(scrape, "jvm_buffer_memory_used_bytes", "id=\"direct\"")),
                    Map.entry("liveThreads", metric(scrape, "jvm_threads_live_threads", "")),
                    Map.entry("openFiles", metric(scrape, "process_files_open_files", "")),
                    Map.entry("poolActive", metric(scrape, "hikaricp_connections_active", "")),
                    Map.entry("poolPending", metric(scrape, "hikaricp_connections_pending", "")),
                    Map.entry("poolCreated", metric(scrape, "hikaricp_connections_creation_seconds_count", "")),
                    Map.entry("queryInflight", metric(scrape, "ontograph_query_inflight", "")),
                    Map.entry("querySuccess", metric(scrape, "ontograph_query_duration_seconds_count", "outcome=\"success\"")),
                    Map.entry("queryInvalid", metric(scrape, "ontograph_query_duration_seconds_count", "outcome=\"invalid\"")));
        }

        private static double metric(String scrape, String name, String label) {
            var matches = Pattern.compile("(?m)^" + name + "(?:\\{([^\\n]*)})? ([^ \\n]+).*$").matcher(scrape).results()
                    .filter(match -> label.isEmpty() || match.group(1) != null && match.group(1).contains(label)).toList();
            assertFalse(matches.isEmpty(), "缺少资源指标：" + name + " " + label);
            return matches.stream().mapToDouble(match -> Double.parseDouble(match.group(2))).sum();
        }

        void stop() throws Exception {
            if (process != null && process.isAlive()) {
                process.destroy();
                if (!process.waitFor(25, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    fail("被测服务未完成优雅停机");
                }
            }
        }

        @Override
        public void close() throws Exception {
            try {
                if (driver != null) driver.close();
            } finally {
                try {
                    stop();
                } finally {
                    http.close();
                    if (setup != null) {
                        setup.close();
                        // 长时间运行后原建库连接可能过期，清理时独立重连，仍只删除本次随机库。
                        try (var connection = DriverManager.getConnection(System.getenv("DORIS_TEST_URL"),
                                System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD")); var statement = connection.createStatement()) {
                            statement.execute("DROP DATABASE IF EXISTS " + database);
                        }
                    }
                    var state = directory.resolve("schemas");
                    if (Files.isDirectory(state)) {
                        try (var paths = Files.walk(state)) {
                            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                        }
                    }
                }
            }
        }
    }
}
