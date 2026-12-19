package org.ontograph.workbench;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;

import static org.junit.jupiter.api.Assertions.*;

/** 模板和零度补齐使用现有Doris随机库，独立HTTP服务，不操作共享FE/BE。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class GraphAnalyticsDorisTest {
    @TempDir Path state;
    private final ObjectMapper json = new ObjectMapper();
    private static final Path EXAMPLE = Path.of("examples/graph-analytics");

    private JsonNode report(org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext server,
                            String phase) throws Exception {
        Path folder = Path.of("target/graph-analytics-reports");
        Files.createDirectories(folder);
        Path output = folder.resolve(phase + "-" + UUID.randomUUID() + ".json");
        var builder = new ProcessBuilder("python3", EXAMPLE.resolve("report.py").toString(), "--url",
                "http://127.0.0.1:" + server.getWebServer().getPort(), "--graph", "analytics");
        builder.environment().put("GRAPH_HTTP_USER", "workbench");
        builder.environment().put("GRAPH_HTTP_PASSWORD", "test-password");
        builder.redirectOutput(output.toFile());
        builder.redirectError(Path.of(output + ".log").toFile());
        var process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "分析脚本未在原期限内结束：" + output);
            assertEquals(0, process.exitValue(), "分析脚本失败，保留报告及日志：" + output);
            return json.readTree(output.toFile());
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    private void assertOracle(JsonNode actual) throws Exception {
        var expected = json.readTree(Path.of("docs/testing/graph-analytics-cases.json").toFile());
        assertEquals(6, actual.path("vertexCount").asInt());
        assertEquals(expected.get("edgeCount"), actual.get("edgeCount"));
        assertEquals(expected.get("selfLoops"), actual.get("selfLoops"));
        assertEquals(expected.get("relationships"), actual.get("relationships"));
        var observed = json.createObjectNode();
        for (var row : actual.path("vertices")) {
            var vertex = row.path("vertex");
            String key = vertex.path("labels").get(0).asText() + ":" + vertex.path("id").asText();
            var values = json.createArrayNode();
            for (var column : expected.get("columns")) values.add(row.get(column.asText()));
            assertFalse(observed.has(key), "同业务ID的不同标签不能合并");
            observed.set(key, values);
        }
        assertEquals(expected.get("vertices"), observed);
    }

    private Set<JsonNode> rows(JsonNode result) {
        var values = new HashSet<JsonNode>();
        result.path("rows").forEach(values::add);
        return values;
    }

    @Test
    void mixedRelations_largeIntAndTextDomains_keepExactIdentityAndProduceHashJoins() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE wide_people (id LARGEINT NOT NULL) UNIQUE KEY(id)" + layout);
            setup.execute("CREATE TABLE text_artifacts (id VARCHAR(64) NOT NULL) UNIQUE KEY(id)" + layout);
            setup.execute("CREATE TABLE wide_links (id BIGINT NOT NULL,src LARGEINT,dst LARGEINT) DUPLICATE KEY(id)" + layout);
            setup.execute("CREATE TABLE mixed_links (id BIGINT NOT NULL,src LARGEINT,dst VARCHAR(64)) DUPLICATE KEY(id)" + layout);
            String first = "170141183460469231731687303715884105725";
            String second = "170141183460469231731687303715884105726";
            setup.execute("INSERT INTO wide_people VALUES (" + first + "),(" + second + ")");
            setup.execute("INSERT INTO text_artifacts VALUES ('" + first + "'),('unlinked')");
            setup.execute("INSERT INTO wide_links VALUES (1," + first + "," + second + "),"
                    + "(2," + first + "," + second + "),(2," + first + "," + second + "),(3," + second + "," + second + ")");
            setup.execute("INSERT INTO mixed_links VALUES (1," + first + ",'" + first + "')");
            var schema = new org.ontograph.metadata.Schema(Map.of(
                    "P", new org.ontograph.metadata.Schema.Mapping("wide_people", "id", null, null, null, null, Map.of()),
                    "A", new org.ontograph.metadata.Schema.Mapping("text_artifacts", "id", null, null, null, null, Map.of())), Map.of(
                    "R", new org.ontograph.metadata.Schema.Mapping("wide_links", "id", "P", "P", "src", "dst", Map.of()),
                    "S", new org.ontograph.metadata.Schema.Mapping("mixed_links", "id", "P", "A", "src", "dst", Map.of())));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/analytics/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    String pattern = switch (direction) {
                        case "OUT" -> "(a)-[r:R|S]->(b)";
                        case "IN" -> "(a)<-[r:R|S]-(b)";
                        default -> "(a)-[r:R|S]-(b)";
                    };
                    String cypher = "MATCH " + pattern + " RETURN a AS vertex,count(DISTINCT r) AS edges,count(DISTINCT b) AS neighbors";
                    var actual = http.call(server, "POST", "/graphs/analytics/query",
                            json.writeValueAsString(Map.of("cypher", cypher, "parameters", Map.of())), true, 200);
                    assertFalse(actual.path("truncated").asBoolean());
                    var observed = new LinkedHashMap<String, List<Integer>>();
                    for (var row : actual.path("rows")) {
                        var vertex = row.get(0);
                        observed.put(vertex.get("labels").get(0).asText() + ":" + vertex.get("id").asText(),
                                List.of(row.get(1).asInt(), row.get(2).asInt()));
                    }
                    Map<String, List<Integer>> expected = switch (direction) {
                        case "OUT" -> Map.of("P:" + first, List.of(3, 2), "P:" + second, List.of(1, 1));
                        case "IN" -> Map.of("P:" + second, List.of(3, 2), "A:" + first, List.of(1, 1));
                        default -> Map.of("P:" + first, List.of(3, 2), "P:" + second, List.of(3, 2), "A:" + first, List.of(1, 1));
                    };
                    assertEquals(expected, observed, direction);
                    String sql = org.ontograph.planner.Compiler.compile(schema, cypher).sql();
                    var explain = new StringBuilder();
                    try (var plan = setup.executeQuery("EXPLAIN " + sql)) {
                        while (plan.next()) explain.append(plan.getString(1)).append('\n');
                    }
                    assertFalse(explain.toString().contains("NESTED LOOP JOIN"), explain.toString());
                    assertTrue(explain.toString().contains("HASH JOIN"), explain.toString());
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void templates_realDorisAndSavedAssets_keepZeroParallelSelfMixedIdentityAndEmptyGraphSemantics() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(EXAMPLE.resolve("doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/analytics/schema?expectedVersion=0",
                        Files.readString(EXAMPLE.resolve("schema.json")), true, 200);
                assertOracle(report(server, "fixture"));
                var templates = json.readTree(EXAMPLE.resolve("queries.json").toFile());
                for (var template : templates) {
                    String cypher = template.path("cypher").asText();
                    var direct = http.call(server, "POST", "/graphs/analytics/query",
                            json.writeValueAsString(Map.of("cypher", cypher, "parameters", Map.of())), true, 200);
                    assertFalse(direct.path("truncated").asBoolean());
                    var content = new QueryAssets.Content(template.path("name").asText(), null, cypher, Map.of());
                    String asset = "/workbench/api/graphs/analytics/queries/" + UUID.randomUUID();
                    http.call(server, "PUT", asset, json.writeValueAsString(Map.of("expectedRevision", 0,
                            "mappingVersion", 1, "content", content)), true, 200);
                    var saved = http.call(server, "POST", asset + "/execute",
                            "{\"revision\":1,\"mappingVersion\":1,\"parameters\":\"{}\"}", true, 200);
                    assertFalse(saved.path("truncated").asBoolean());
                    assertEquals(direct.get("columns"), saved.get("columns"));
                    assertEquals(direct.path("rows").size(), saved.path("rows").size());
                    assertEquals(rows(direct), rows(saved));
                }
                setup.execute("TRUNCATE TABLE analytics_knows");
                setup.execute("TRUNCATE TABLE analytics_uses");
                var emptyEdges = report(server, "empty-edges");
                assertEquals(6, emptyEdges.path("vertexCount").asInt());
                assertEquals(0, emptyEdges.path("edgeCount").asInt());
                for (var vertex : emptyEdges.path("vertices")) {
                    assertEquals(0, vertex.path("totalDegree").asInt());
                    assertEquals(0, vertex.path("neighbors").asInt());
                }
                setup.execute("TRUNCATE TABLE analytics_people");
                setup.execute("TRUNCATE TABLE analytics_artifacts");
                var emptyGraph = report(server, "empty-graph");
                assertEquals(0, emptyGraph.path("vertexCount").asInt());
                assertEquals(0, emptyGraph.path("edgeCount").asInt());
                assertTrue(emptyGraph.path("vertices").isEmpty());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
