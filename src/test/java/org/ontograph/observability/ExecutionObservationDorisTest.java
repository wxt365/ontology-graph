package org.ontograph.observability;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.bolt.BoltServer;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 指标、独立运维端点与真实 Doris 执行状态同时验证，避免只用 Mock 证明生产装配。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class ExecutionObservationDorisTest {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;

    private void populate(Statement setup) throws Exception {
        for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
            if (!sql.isBlank()) setup.execute(sql);
    }

    @Test
    void queries_modesTraversalWorkAndPendingBoltBuffers_areVisibleWithoutExposingData() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            try (var server = start(url)) {
                var service = server.getBean(GraphService.class);
                var registry = server.getBean(MeterRegistry.class);
                var published = service.publish("private-graph", GraphFixtures.load(Path.of("examples/modern/schema.json")));
                service.query(published, "MATCH (n:person {name:$value}) RETURN n.name", Map.of("value", "marko"));
                assertThrows(IllegalArgumentException.class, () -> service.query(published, "CREATE (n)", Map.of()));
                service.query(published, "MATCH p=(a:person {name:'marko'})-[:knows*1..2]->(b:person) RETURN p", Map.of());
                service.query(published, "MATCH (a:person {name:'marko'}),(b:person {name:'josh'}),p=shortestPath((a)-[:knows*]->(b)) RETURN p,length(p)", Map.of());
                assertEquals(1, registry.get("ontograph.query.execution.duration").tags("mode", "frontier", "outcome", "success").timer().count());
                assertEquals(1, registry.get("ontograph.query.execution.duration").tags("mode", "shortest", "outcome", "success").timer().count());
                assertEquals(3, registry.get("ontograph.query.work").tag("kind", "layers").counter().count());
                assertEquals(4, registry.get("ontograph.query.work").tag("kind", "neighbors").counter().count());
                assertEquals(3, registry.get("ontograph.query.work").tag("kind", "candidates").counter().count());
                assertEquals(2, registry.get("ontograph.query.frontier.peak").tag("mode", "frontier").summary().max());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none(), Config.builder().withFetchSize(1).build());
                     var session = driver.session(SessionConfig.forDatabase("private-graph"))) {
                    var result = session.run("MATCH (n:person) RETURN n.name");
                    assertEquals(1, registry.get("ontograph.bolt.results.reserved").gauge().value());
                    assertEquals(1, registry.get("ontograph.bolt.results.buffered").gauge().value());
                    assertTrue(registry.get("ontograph.bolt.rows.buffered").gauge().value() > 0);
                    assertEquals(0, json.readTree(management(server, "graphqueries", "GET", 200)).get("total").asInt(), "服务执行结束与驱动结果生命周期是两种状态");
                    result.consume();
                    assertEquals(0, registry.get("ontograph.bolt.results.reserved").gauge().value());
                    assertEquals(0, registry.get("ontograph.bolt.rows.buffered").gauge().value());
                }
                String scrape = management(server, "prometheus", "GET", 200);
                assertTrue(scrape.contains("ontograph_query_execution_duration_seconds_bucket"));
                assertTrue(scrape.contains("mode=\"frontier\""));
                assertTrue(scrape.contains("ontograph_doris_executions_total"));
                assertTrue(scrape.contains("ontograph_bolt_results_buffered"));
                for (String secret : List.of("MATCH", "marko", "private-graph", "jdbc:mysql"))
                    assertFalse(scrape.contains(secret));
                management(server, "graphqueries", "POST", 405);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void activeDorisQuery_reportsItsPhaseAndCancellation_thenDisappearsAndAllowsReuse() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            String view = "observation_sleep_" + UUID.randomUUID().toString().replace("-", "");
            setup.execute("CREATE VIEW " + view + " AS SELECT CAST(number AS BIGINT) AS id,SLEEP(15) AS pause FROM numbers(\"number\"=\"1\")");
            try (var server = start(url); var executor = Executors.newSingleThreadExecutor()) {
                var service = server.getBean(GraphService.class);
                var registry = server.getBean(MeterRegistry.class);
                var published = service.publish("private-graph", new Schema(Map.of("V", GraphFixtures.mapping(view, "id", null, null, null, null, Map.of("pause", "pause"))), Map.of()));
                var token = new QueryCancellation();
                try {
                    var pending = executor.submit(() -> service.query(published, "MATCH (n:V) RETURN n.pause", Map.of(), token));
                    assertTrue(waitForQuery(setup, view, true, 5000), "Doris 中没有观察到本测试语句执行");
                    String body = management(server, "graphqueries", "GET", 200);
                    var active = json.readTree(body);
                    assertEquals(1, active.get("total").asInt());
                    assertFalse(active.get("truncated").asBoolean());
                    assertEquals("execute", active.at("/queries/0/stage").asText());
                    assertEquals("sql", active.at("/queries/0/mode").asText());
                    assertTrue(active.at("/queries/0/jdbcActive").asBoolean());
                    assertEquals(1, active.at("/queries/0/sqlExecutions").asInt());
                    assertEquals(1, active.at("/queries/0/schemaVersion").asInt());
                    UUID.fromString(active.at("/queries/0/requestId").asText());
                    for (String secret : List.of("MATCH", "pause", view, "private-graph", "jdbc:mysql"))
                        assertFalse(body.contains(secret));
                    token.cancel();
                    assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS)).getCause());
                    assertTrue(waitForQuery(setup, view, false, 3000), "取消后 Doris 仍在执行测试语句");
                    assertEquals(0, json.readTree(management(server, "graphqueries", "GET", 200)).get("total").asInt());
                    assertEquals(0, registry.get("ontograph.doris.statements.active").gauge().value());
                    assertEquals(0, registry.get("ontograph.doris.cancellations.active").gauge().value());
                    assertEquals(1, registry.get("ontograph.doris.cancellations.requested").counter().count());
                    assertTrue(registry.get("ontograph.doris.cancellations.attempts").counter().count() >= 1);
                    var fast = service.publish("fast", GraphFixtures.load(Path.of("examples/modern/schema.json")));
                    assertEquals(4, ((Number) service.query(fast, "MATCH (n:person) RETURN count(*)", Map.of()).rows().getFirst().getFirst()).intValue());
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                } finally {
                    token.cancel();
                }
            }
        });
    }

    private static boolean waitForQuery(Statement setup, String view, boolean expected, int timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        do {
            boolean found = false;
            try (var rows = setup.executeQuery("SHOW FULL PROCESSLIST")) {
                while (rows.next()) {
                    String sql = rows.getString("Info");
                    if (sql != null && sql.contains(view)) found = true;
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private ServletWebServerApplicationContext start(String url) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class,
                "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.port=0",
                "--graph.state-dir=" + state, "--graph.jdbc-url=" + url, "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private String management(ServletWebServerApplicationContext server, String endpoint, String method, int expected) throws Exception {
        int port = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/" + endpoint)).timeout(java.time.Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return response.body();
    }
}
