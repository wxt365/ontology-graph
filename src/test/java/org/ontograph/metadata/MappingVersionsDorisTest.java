package org.ontograph.metadata;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.bolt.BoltServer;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 本地状态目录的版本切换及回滚，使用现有 Doris 的随机库，不执行 FE 故障或持续负载。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class MappingVersionsDorisTest {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;
    @TempDir
    Path analysis;

    private void populate(Statement setup) throws Exception {
        for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
            if (!command.isBlank()) setup.execute(command);
    }

    private Schema original() throws Exception {
        return GraphFixtures.load(Path.of("examples/modern/schema.json"));
    }

    private Schema renamed() throws Exception {
        var original = original();
        var vertices = new LinkedHashMap<>(original.vertices());
        var person = vertices.get("person");
        var properties = new LinkedHashMap<>(person.properties());
        properties.put("screenName", properties.remove("name"));
        vertices.put("person", person.withProperties(properties));
        return new Schema(vertices, original.edges(), original.identityLabels());
    }

    @Test
    void versions_publishRollbackRestartAndBufferedDriverResults_useExplicitSnapshotsAndMonotonicVersions() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            try (var server = start(url)) {
                assertEquals("GRAPH_NOT_FOUND", request(server, "GET", "schema/versions", "", 404).get("code").asText());
                request(server, "PUT", "schema?expectedVersion=0", json.writeValueAsString(original()), 200);
                var snapshot = server.getBean(GraphService.class).schema("example").orElseThrow();
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.builder().withDatabase("example").withFetchSize(1).build())) {
                    var pending = session.run("MATCH (n:person) RETURN n.name ORDER BY n.name");
                    assertEquals("josh", pending.next().get(0).asString());
                    assertEquals(2, request(server, "PUT", "schema?expectedVersion=1", json.writeValueAsString(renamed()), 200).get("version").asLong());
                    assertEquals(List.of("marko", "peter", "vadas"), pending.list(row -> row.get(0).asString()));
                    assertEquals("[[\"josh\"],[\"marko\"],[\"peter\"],[\"vadas\"]]", query(server, "MATCH (n:person) RETURN n.screenName ORDER BY n.screenName").get("rows").toString());
                    assertEquals(400, raw(server, "POST", "query", json.writeValueAsString(Map.of("cypher", "MATCH (n:person) RETURN n.name"))).statusCode());
                    var old = server.getBean(GraphService.class).query(snapshot, "MATCH (n:person) RETURN n.name ORDER BY n.name", Map.of());
                    assertEquals(1, old.version());
                    assertEquals(4, old.rows().size());
                    assertEquals(json.valueToTree(original()), request(server, "GET", "schema/versions/1", "", 200).get("schema"));
                    var rolled = request(server, "POST", "schema/rollback", "{\"version\":1,\"expectedVersion\":2}", 200);
                    assertEquals(3, rolled.get("version").asInt());
                    assertEquals(json.valueToTree(original()), rolled.get("schema"));
                    assertEquals(4, session.run("MATCH (n:person) RETURN n.name").list().size());
                }
                assertEquals("VERSION_CONFLICT", request(server, "PUT", "schema?expectedVersion=2", json.writeValueAsString(renamed()), 409).get("code").asText());
                assertEquals("VERSION_CONFLICT", request(server, "POST", "schema/rollback", "{\"version\":2,\"expectedVersion\":2}", 409).get("code").asText());
                assertEquals(4, request(server, "PUT", "schema?expectedVersion=3", json.writeValueAsString(original()), 200).get("version").asLong());
                request(server, "PUT", "schema?expectedVersion=0", json.writeValueAsString(original()), 409);
                var first = request(server, "GET", "schema/versions?limit=2", "", 200);
                assertEquals("[{\"version\":4,\"current\":true},{\"version\":3,\"current\":false}]", first.get("versions").toString());
                assertEquals(3, first.get("nextBeforeVersion").asInt());
                var last = request(server, "GET", "schema/versions?limit=2&beforeVersion=3", "", 200);
                assertEquals("[{\"version\":2,\"current\":false},{\"version\":1,\"current\":false}]", last.get("versions").toString());
                assertTrue(last.get("nextBeforeVersion").isNull());
                request(server, "GET", "schema/versions/99", "", 404);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var restarted = start(url)) {
                assertEquals(4, request(restarted, "GET", "schema", "", 200).get("version").asInt());
                assertEquals(5, request(restarted, "POST", "schema/rollback", "{\"version\":2,\"expectedVersion\":4}", 200).get("version").asInt());
                assertEquals(5, query(restarted, "MATCH (n:person) RETURN n.screenName").get("version").asInt());
                assertEquals(5, request(restarted, "GET", "schema/versions", "", 200).get("versions").size());
            }
        });
    }

    @Test
    void rollback_changedOrMissingDorisColumns_revalidatesBeforeCommitAndKeepsHistoryReadable() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            String correct = "CREATE VIEW historical_people AS SELECT person_id AS id,full_name AS name FROM people";
            setup.execute(correct);
            var historical = new Schema(Map.of("P", GraphFixtures.mapping("historical_people", "id", null, null, null, null, Map.of("name", "name"))), Map.of());
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(historical), 200);
                request(server, "PUT", "schema", json.writeValueAsString(original()), 200);
                byte[] current = Files.readAllBytes(state.resolve("example.json"));
                setup.execute("DROP VIEW historical_people");
                assertEquals("INVALID_SCHEMA_ROLLBACK", request(server, "POST", "schema/rollback", "{\"version\":1,\"expectedVersion\":2}", 400).get("code").asText());
                assertArrayEquals(current, Files.readAllBytes(state.resolve("example.json")));
                assertEquals(json.valueToTree(historical), request(server, "GET", "schema/versions/1", "", 200).get("schema"));
                setup.execute("CREATE VIEW historical_people AS SELECT CAST(person_id AS DOUBLE) AS id,full_name AS name FROM people");
                request(server, "POST", "schema/rollback", "{\"version\":1,\"expectedVersion\":2}", 400);
                assertArrayEquals(current, Files.readAllBytes(state.resolve("example.json")));
                assertEquals(2, request(server, "GET", "schema/versions", "", 200).get("versions").size());
                assertFalse(Files.exists(state.resolve(".history/example/3.json")));
                setup.execute("DROP VIEW historical_people");
                setup.execute(correct);
                assertEquals(3, request(server, "POST", "schema/rollback", "{\"version\":1,\"expectedVersion\":2}", 200).get("version").asInt());
                assertEquals(4, query(server, "MATCH (p:P) RETURN p.name").get("rows").size());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void twoServices_sharedLocalDirectory_allowOneWriterAndObserveCommittedVersionsWithoutRestart() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            // 只共享映射目录。异步作业卷由各实例独占，不能用它模拟共享元数据。
            try (var first = start(url); var second = start(url, analysis.resolve("second"))) {
                request(first, "PUT", "schema?expectedVersion=0", json.writeValueAsString(original()), 200);
                assertEquals(1, request(second, "GET", "schema", "", 200).get("version").asInt());
                try (var executor = Executors.newFixedThreadPool(2)) {
                    var start = new CountDownLatch(1);
                    var a = executor.submit(() -> {
                        start.await();
                        return raw(first, "PUT", "schema?expectedVersion=1", json.writeValueAsString(renamed()));
                    });
                    var b = executor.submit(() -> {
                        start.await();
                        return raw(second, "PUT", "schema?expectedVersion=1", json.writeValueAsString(original()));
                    });
                    start.countDown();
                    var responses = List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
                    assertEquals(1, responses.stream().filter(response -> response.statusCode() == 200).count());
                    assertEquals(1, responses.stream().filter(response -> response.statusCode() == 409 || response.statusCode() == 503).count());
                }
                assertEquals(2, request(first, "GET", "schema", "", 200).get("version").asInt());
                assertEquals(request(first, "GET", "schema", "", 200), request(second, "GET", "schema", "", 200));
                assertEquals(2, request(second, "GET", "schema/versions", "", 200).get("versions").size());
                request(second, "POST", "schema/rollback", "{\"version\":1,\"expectedVersion\":2}", 200);
                assertEquals(3, query(first, "MATCH (p:person) RETURN p.name").get("version").asInt());
                for (var server : List.of(first, second))
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    private ServletWebServerApplicationContext start(String url) {
        return start(url, analysis.resolve("first"));
    }

    private ServletWebServerApplicationContext start(String url, Path analysisDirectory) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class,
                "--graph.analysis.state-dir=" + analysisDirectory,
                "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.port=0",
                "--graph.state-dir=" + state, "--graph.jdbc-url=" + url, "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private JsonNode query(ServletWebServerApplicationContext server, String cypher) throws Exception {
        return request(server, "POST", "query", json.writeValueAsString(Map.of("cypher", cypher)), 200);
    }

    private HttpResponse<String> raw(ServletWebServerApplicationContext server, String method, String route, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/graphs/example/" + route))
                .header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(15)).method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body, int expected) throws Exception {
        var response = raw(server, method, route, body);
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
