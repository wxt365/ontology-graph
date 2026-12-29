package org.ontograph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.ontograph.bolt.BoltServer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 用真实 HTTP/Bolt 客户端验证认证边界，运维入口必须来自独立 Servlet 上下文。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class HttpAuthenticationDorisTest {
    private static final String HTTP_USER = "http-service", HTTP_PASSWORD = "test:HTTP-密钥";
    private static final String BOLT_USER = "bolt-service", BOLT_PASSWORD = "test-bolt-password";
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    @TempDir
    Path state;

    @Test
    void request_authenticatedRestAndBoltKeepIndependentAccountsAndOperationsStayReachable() throws Exception {
        withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            try (var server = start(url)) {
                int port = server.getWebServer().getPort();
                int management = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                assertNotEquals(port, management);
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
                String credentials = basic(HTTP_USER, HTTP_PASSWORD);
                var denied = request(port, "PUT", "/graphs/modern/schema?expectedVersion=0", schema, null, 401);
                assertEquals("UNAUTHORIZED", json.readTree(denied.body()).get("code").asText());
                assertTrue(denied.headers().firstValue("WWW-Authenticate").orElseThrow().contains("OntoGraph"));
                assertFalse(Files.exists(state.resolve("modern.json")));
                for (String route : List.of("schema", "query", "quality/check"))
                    request(port, route.equals("schema") ? "GET" : "POST", "/graphs/modern/" + route, "{}", null, 401);
                var wrong = request(port, "GET", "/graphs/modern/schema", "", basic(BOLT_USER, BOLT_PASSWORD), 401);
                assertEquals(denied.body(), wrong.body());

                request(management, "GET", "/actuator/health/liveness", "", null, 200);
                request(management, "GET", "/actuator/health/readiness", "", null, 200);
                request(port, "GET", "/actuator/health", "", null, 401);
                request(port, "GET", "/actuator/health", "", credentials, 404);
                request(management, "GET", "/actuator/graphqueries", "", null, 200);
                request(port, "GET", "/actuator/graphqueries", "", null, 401);
                request(port, "GET", "/actuator/graphqueries", "", credentials, 404);
                request(port, "PUT", "/graphs/modern/schema?expectedVersion=0", schema, credentials, 200);
                for (int i = 0; i < 3; i++) {
                    var read = request(port, "GET", "/graphs/modern/schema", "", credentials, 200);
                    assertEquals(1, json.readTree(read.body()).get("version").asLong());
                    assertTrue(read.headers().allValues("Set-Cookie").isEmpty());
                }
                request(port, "GET", "/graphs/modern/schema", "", null, 401);
                var result = request(port, "POST", "/graphs/modern/query",
                        "{\"cypher\":\"MATCH (n:person {name:$name}) RETURN n.name\",\"parameters\":{\"name\":\"marko\"}}", credentials, 200);
                assertEquals("marko", json.readTree(result.body()).at("/rows/0/0").asText());
                var quality = json.readTree(request(port, "POST", "/graphs/modern/quality/check", "{}", credentials, 200).body());
                assertTrue(quality.get("complete").asBoolean(), quality.toString());
                assertTrue(quality.get("valid").asBoolean());
                request(port, "POST", "/graphs/modern/query", "{", credentials, 400);
                request(port, "POST", "/graphs/modern/query", "{\"cypher\":\"CREATE (n)\"}", credentials, 400);

                String bolt = "bolt://127.0.0.1:" + server.getBean(BoltServer.class).port();
                try (var driver = GraphDatabase.driver(bolt, AuthTokens.basic(BOLT_USER, BOLT_PASSWORD));
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    assertEquals(4, session.run("MATCH (n:person) RETURN count(*)").single().get(0).asInt());
                }
                try (var wrongDriver = GraphDatabase.driver(bolt, AuthTokens.basic(HTTP_USER, HTTP_PASSWORD))) {
                    assertThrows(AuthenticationException.class, wrongDriver::verifyConnectivity);
                }
                var scrape = request(management, "GET", "/actuator/prometheus", "", null, 200).body();
                assertTrue(scrape.contains("ontograph_query_duration_seconds"));
                assertTrue(scrape.contains("hikaricp_connections_active"));
                assertFalse(scrape.contains(HTTP_PASSWORD));
                assertFalse(scrape.contains(BOLT_PASSWORD));
                request(management, "GET", "/graphs/modern/schema", "", credentials, 404);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void request_managementPathAliasCannotExemptMatchingBusinessRouteFromAuthentication() throws Exception {
        withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            try (var server = start(url, "--management.endpoints.web.base-path=/graphs", "--management.endpoints.web.path-mapping.health=modern/schema",
                    "--management.endpoints.web.path-mapping.graphqueries=modern/query")) {
                int port = server.getWebServer().getPort();
                int management = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                // 先访问别名运维端点，使框架初始化端点路径匹配器，再验证业务路由不能获得放行。
                assertEquals("UP", json.readTree(request(management, "GET", "/graphs/modern/schema", "", null, 200).body()).get("status").asText());
                request(management, "GET", "/graphs/modern/query", "", null, 200);
                request(port, "GET", "/graphs/modern/query", "", null, 401);
                request(port, "POST", "/graphs/modern/query", "{}", null, 401);
                request(port, "GET", "/graphs/modern/schema", "", null, 401);
                request(port, "PUT", "/graphs/modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), basic(HTTP_USER, HTTP_PASSWORD), 200);
                request(port, "GET", "/graphs/modern/schema", "", null, 401);
                JsonNode published = json.readTree(request(port, "GET", "/graphs/modern/schema", "", basic(HTTP_USER, HTTP_PASSWORD), 200).body());
                assertEquals(1, published.get("version").asLong());
            }
        });
    }

    /**
     * 小样本真实HTTP入口基准，只比较认证与Doris阶段，不作为吞吐或容量验收。
     */
    @Test
    void authentication_realEntrySeparatesCredentialCpuFromDorisTime() throws Exception {
        withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            for (long ttl : new long[]{0, 60000}) {
                try (var server = start(url, "--graph.bolt.enabled=false", "--graph.http.authentication-cache-millis=" + ttl)) {
                    int port = server.getWebServer().getPort();
                    String credentials = basic(HTTP_USER, HTTP_PASSWORD);
                    request(port, "PUT", "/graphs/modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), credentials, 200);
                    var registry = server.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                    for (int n = 0; n < 2; n++) request(port, "GET", "/graphs/modern/schema", "", credentials, 200);
                    var auth = registry.get("ontograph.http.authentication.duration").timer();
                    var cpu = registry.get("ontograph.http.authentication.cpu").timer();
                    var sql = registry.get("ontograph.doris.statement.duration").tag("outcome", "success").timer();
                    double authBefore = auth.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS), cpuBefore = cpu.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS);
                    long sqlBefore = sql.count(), started = System.nanoTime();
                    for (int n = 0; n < 12; n++) request(port, "GET", "/graphs/modern/schema", "", credentials, 200);
                    double elapsed = (System.nanoTime() - started) / 1_000_000.0;
                    assertEquals(sqlBefore, sql.count(), "只读schema入口不能混入Doris耗时");
                    System.out.printf(Locale.ROOT, "AUTH_ENTRY_SAMPLE cacheMillis=%d requests=12 elapsedMs=%.3f authMs=%.3f authCpuMs=%.3f dorisStatements=0%n", ttl, elapsed, auth.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) - authBefore, cpu.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) - cpuBefore);
                    long count = sql.count();
                    double dbBefore = sql.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS);
                    for (int n = 0; n < 4; n++) {
                        var response = request(port, "POST", "/graphs/modern/query", "{\"cypher\":\"MATCH (n:person) RETURN count(*)\"}", credentials, 200);
                        assertEquals(4, json.readTree(response.body()).at("/rows/0/0").asInt());
                    }
                    System.out.printf(Locale.ROOT, "AUTH_DORIS_SAMPLE cacheMillis=%d requests=4 statements=%d dorisMs=%.3f verified=%.0f cached=%.0f%n", ttl, sql.count() - count, sql.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) - dbBefore, registry.get("ontograph.http.authentication").tag("outcome", "verified").counter().count(), registry.get("ontograph.http.authentication").tag("outcome", "cached").counter().count());
                    assertEquals(ttl == 0 ? 19 : 1, registry.get("ontograph.http.authentication").tag("outcome", "verified").counter().count());
                }
            }
        });
    }

    private ServletWebServerApplicationContext start(String url, String... additional) {
        var arguments = new ArrayList<>(List.of("--server.port=0", "--management.server.port=0", "--graph.bolt.port=0", "--graph.state-dir=" + state,
                // 测试驱动只作为客户端使用，不让其类路径触发默认 localhost:7687 探针。
                "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration",
                "--graph.jdbc-url=" + url, "--graph.http.username=" + HTTP_USER, "--graph.http.password=" + HTTP_PASSWORD,
                "--graph.bolt.username=" + BOLT_USER, "--graph.bolt.password=" + BOLT_PASSWORD,
                "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        arguments.addAll(Arrays.asList(additional));
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, arguments.toArray(String[]::new));
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> request(int port, String method, String path, String body, String authorization, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) builder.header("Authorization", authorization);
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return response;
    }
}
