package org.ontograph.quality;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 使用允许重复和空键的专用 Doris 表，验证发布元数据校验与显式数据扫描的边界。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class DataQualityDorisTest {
    private static final String A = "9223372036854775808", B = "9223372036854775809", MISSING = "9223372036854775810";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;

    @Test
    void checkQuality_reportsRealViolationsAndBoundedSamplesWithoutChangingPublishedVersion() throws Exception {
        withDatabase((url, setup) -> {
            String layout = " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE quality_parent (id LARGEINT NULL,name VARCHAR(32))" + layout);
            setup.execute("CREATE TABLE quality_child LIKE quality_parent");
            setup.execute("CREATE TABLE quality_edge (id VARCHAR(32) NULL,src LARGEINT,dst LARGEINT)" + layout);
            setup.execute("INSERT INTO quality_parent VALUES (" + A + ",'a'),(" + A + ",'duplicate'),(" + B + ",'b'),(" + B + ",'duplicate'),(" + B + ",'third'),(NULL,'null')");
            setup.execute("INSERT INTO quality_child VALUES (" + A + ",'valid'),(" + MISSING + ",'outside'),(NULL,'null')");
            setup.execute("INSERT INTO quality_edge VALUES ('e1'," + A + "," + A + "),('e1'," + A + "," + A + "),"
                    + "('e2'," + MISSING + "," + A + "),('e3',NULL," + A + "),('e4'," + A + "," + MISSING + "),"
                    + "('e5'," + A + ",NULL),('e6'," + MISSING + ",9223372036854775811),(NULL," + A + "," + A + ")");
            var vertices = new LinkedHashMap<String, Schema.Mapping>();
            vertices.put("Person", GraphFixtures.mapping("quality_parent", "id", null, null, null, null, Map.of("name", "name")));
            vertices.put("Child", GraphFixtures.mapping("quality_child", "id", null, null, null, null, Map.of("name", "name")));
            var schema = new Schema(vertices, Map.of("R", GraphFixtures.mapping("quality_edge", "id", "Person", "Person", "src", "dst", Map.of())),
                    Map.of("Child", "Person"));
            try (var server = (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class,
                    "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.enabled=false", "--graph.state-dir=" + state,
                    "--graph.jdbc-url=" + url, "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
                var published = request(server, "PUT", "schema", json.writeValueAsString(schema), 200);
                assertEquals(1, published.get("version").asLong(), "发布不会隐式扫描源 ID 的重复或空值");
                byte[] saved = Files.readAllBytes(state.resolve("source.json"));
                var report = request(server, "POST", "quality/check", "{\"maxExamples\":1}", 200);
                assertTrue(report.get("complete").asBoolean(), report.toString());
                assertFalse(report.get("valid").asBoolean());
                assertEquals(1, report.get("version").asLong());
                assertEquals(9, report.get("plannedChecks").asInt());
                assertEquals(9, report.get("completedChecks").asInt());
                var checks = new HashMap<String, JsonNode>();
                report.get("checks").forEach(check -> checks.put(check.get("target").asText() + ":" + check.get("label").asText()
                        + ":" + check.get("rule").asText(), check));
                var expected = Map.of("VERTEX:Person:NULL_ID", 1L, "VERTEX:Person:DUPLICATE_ID", 2L,
                        "VERTEX:Child:NULL_ID", 1L, "VERTEX:Child:DUPLICATE_ID", 0L, "VERTEX:Child:IDENTITY_SUBSET", 1L,
                        "EDGE:R:NULL_ID", 1L, "EDGE:R:DUPLICATE_ID", 1L, "EDGE:R:DANGLING_SOURCE", 3L, "EDGE:R:DANGLING_TARGET", 3L);
                for (var entry : expected.entrySet()) {
                    var check = checks.get(entry.getKey());
                    assertNotNull(check);
                    assertEquals(entry.getValue().longValue(), check.get("violations").asLong(), entry.getKey());
                    assertEquals(entry.getValue() == 0 ? "PASSED" : "FAILED", check.get("status").asText());
                    assertTrue(check.get("examples").size() <= 1);
                }
                var duplicate = checks.get("VERTEX:Person:DUPLICATE_ID");
                assertEquals("IDS", duplicate.get("unit").asText());
                assertTrue(duplicate.get("examplesTruncated").asBoolean());
                String sampledId = duplicate.at("/examples/0/id").asText();
                assertTrue(Set.of(A, B).contains(sampledId));
                assertEquals(sampledId.equals(A) ? 2 : 3, duplicate.at("/examples/0/occurrences").asInt());
                assertTrue(checks.get("VERTEX:Person:NULL_ID").at("/examples/0/id").isNull());
                assertEquals(MISSING, checks.get("VERTEX:Child:IDENTITY_SUBSET").at("/examples/0/id").asText());
                assertTrue(checks.get("EDGE:R:DANGLING_SOURCE").get("examplesTruncated").asBoolean());
                assertArrayEquals(saved, Files.readAllBytes(state.resolve("source.json")));

                var scoped = request(server, "POST", "quality/check",
                        "{\"vertices\":[],\"edges\":[\"R\"],\"checks\":[\"DANGLING_SOURCE\",\"DANGLING_TARGET\"],\"maxExamples\":0}", 200);
                assertEquals(2, scoped.get("checks").size());
                for (var check : scoped.get("checks")) {
                    assertEquals(3, check.get("violations").asLong());
                    assertTrue(check.get("examples").isEmpty());
                    assertTrue(check.get("examplesTruncated").asBoolean());
                }
                assertEquals("INVALID_QUALITY_CHECK", request(server, "POST", "quality/check", "{\"maxChecks\":8}", 400).get("code").asText());
                assertEquals("INVALID_QUALITY_CHECK", request(server, "POST", "quality/check", "{\"vertices\":[\"missing\"]}", 400).get("code").asText());
                assertEquals(5, request(server, "POST", "query", "{\"cypher\":\"MATCH (n:Person) RETURN count(*)\"}", 200).at("/rows/0/0").asInt());

                // 仅修复本次随机库的数据，映射版本不变；重新检查须反映当前源数据。
                setup.execute("TRUNCATE TABLE quality_edge");
                setup.execute("TRUNCATE TABLE quality_child");
                setup.execute("TRUNCATE TABLE quality_parent");
                setup.execute("INSERT INTO quality_parent VALUES (" + A + ",'a'),(" + B + ",'b')");
                setup.execute("INSERT INTO quality_child VALUES (" + A + ",'valid')");
                setup.execute("INSERT INTO quality_edge VALUES ('e1'," + A + "," + B + "),('e2'," + B + "," + A + ")");
                var repaired = request(server, "POST", "quality/check", "{}", 200);
                assertTrue(repaired.get("complete").asBoolean(), repaired.toString());
                assertTrue(repaired.get("valid").asBoolean());
                assertEquals(1, repaired.get("version").asLong());
                for (var check : repaired.get("checks")) {
                    assertEquals(0, check.get("violations").asLong());
                    assertTrue(check.get("examples").isEmpty());
                }
                assertArrayEquals(saved, Files.readAllBytes(state.resolve("source.json")));
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/graphs/source/" + route))
                .header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(15))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
