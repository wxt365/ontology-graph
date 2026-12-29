package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

import static org.junit.jupiter.api.Assertions.*;

/** 本机现有Doris随机库：独立集合参考、真实REST/Bolt、资产和固定卡片。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class LocalGraphAnalysisDorisTest {
    @TempDir Path state;
    private final ObjectMapper json = new ObjectMapper();
    private record Saved(String asset, String board, Map<String, Object> options) {}
    private String id(String label, Object value) {
        return ElementLookup.scope("local") + GraphValue.elementId(false, label, value);
    }
    private Map<String, Object> endpoint(String value) { return Map.of("elementId", id("P", value)); }
    private Map<String, Object> jaccard(String a, String b, String direction) {
        return Map.of("mappingVersion", 1, "relationshipTypes", List.of("R", "S"), "direction", direction,
                "pairs", List.of(Map.of("left", endpoint(a), "right", endpoint(b))));
    }
    private Map<String, Object> cycle(String... values) {
        return Map.of("mappingVersion", 1, "relationshipTypes", List.of("R"),
                "vertices", Arrays.stream(values).map(this::endpoint).toList());
    }
    private String request(String procedure, Object options) throws Exception {
        return json.writeValueAsString(Map.of("cypher", "CALL algo." + procedure + "($options)", "parameters", Map.of("options", options)));
    }

    @Test
    void procedures_staticGraphMatchIndependentReferenceAndShareRestBoltAssets() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE people (id VARCHAR(32) NOT NULL) DUPLICATE KEY(id)" + layout);
            setup.execute("CREATE TABLE software (id VARCHAR(32) NOT NULL) DUPLICATE KEY(id)" + layout);
            setup.execute("CREATE TABLE relations (id VARCHAR(32) NOT NULL,src VARCHAR(32),dst VARCHAR(32)) DUPLICATE KEY(id)" + layout);
            setup.execute("CREATE TABLE uses (id VARCHAR(32) NOT NULL,src VARCHAR(32),dst VARCHAR(32)) DUPLICATE KEY(id)" + layout);
            setup.execute("INSERT INTO people VALUES ('a'),('a'),('b'),('c'),('d'),('z')");
            setup.execute("INSERT INTO software VALUES ('c'),('c')");
            setup.execute("INSERT INTO relations VALUES ('1','a','c'),('2','b','c'),('3','a','b'),('4','a','c'),"
                    + "('4','a','c'),('5','d','d'),('dangling','a','missing')");
            setup.execute("INSERT INTO uses VALUES ('s1','a','c'),('s2','b','c'),('s3','missing','c')");
            var schema = new Schema(Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of()),
                    "S", GraphFixtures.mapping("software", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("relations", "id", "P", "P", "src", "dst", Map.of()),
                            "S", GraphFixtures.mapping("uses", "id", "P", "S", "src", "dst", Map.of())));
            var http = new WorkbenchDorisTest(); http.state = state;
            var reference = List.of(List.of(id("P", "a"), id("P", "c")), List.of(id("P", "b"), id("P", "c")),
                    List.of(id("P", "a"), id("P", "b")), List.of(id("P", "d"), id("P", "d")),
                    List.of(id("P", "a"), id("S", "c")), List.of(id("P", "b"), id("S", "c")));
            try (var server = http.startWithBolt(url)) {
                http.call(server, "PUT", "/graphs/local/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    for (var pair : List.of(List.of("a", "b"), List.of("a", "a"), List.of("d", "z"), List.of("z", "z"))) {
                        var result = http.call(server, "POST", "/graphs/local/query", request("jaccard", jaccard(pair.get(0), pair.get(1), direction)), true, 200);
                        var left = neighbors(reference, id("P", pair.get(0)), direction);
                        var right = neighbors(reference, id("P", pair.get(1)), direction);
                        var common = new HashSet<>(left); common.retainAll(right);
                        var union = new HashSet<>(left); union.addAll(right);
                        assertEquals(left.size(), result.at("/rows/0/2").asLong());
                        assertEquals(right.size(), result.at("/rows/0/3").asLong());
                        assertEquals(common.size(), result.at("/rows/0/4").asLong());
                        assertEquals(union.size(), result.at("/rows/0/5").asLong());
                        if (union.isEmpty()) assertTrue(result.at("/rows/0/6").isNull());
                        else assertEquals((double) common.size() / union.size(), result.at("/rows/0/6").asDouble(), 1e-12);
                        assertFalse(result.path("truncated").asBoolean());
                    }
                }
                var dag = http.call(server, "POST", "/graphs/local/query", request("cycleDetection", cycle("a", "b", "c", "z")), true, 200);
                assertFalse(dag.at("/rows/0/0").asBoolean());
                assertTrue(dag.at("/rows/0/1").isNull());
                assertEquals(4, dag.at("/rows/0/2").size());
                var loop = http.call(server, "POST", "/graphs/local/query", request("cycleDetection", cycle("d", "z")), true, 200);
                assertTrue(loop.at("/rows/0/0").asBoolean());
                assertEquals(1, loop.at("/rows/0/1/edges").size());
                assertEquals(id("P", "d"), loop.at("/rows/0/1/vertices/0/elementId").asText());
                assertTrue(loop.at("/rows/0/2").isNull());
                var savedAssets = new ArrayList<Saved>();
                for (String procedure : List.of("jaccard", "cycleDetection")) {
                    Map<String, Object> options = procedure.equals("jaccard") ? jaccard("a", "b", "OUT") : cycle("d", "z");
                    try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(org.ontograph.bolt.BoltServer.class).port(), AuthTokens.none());
                         var session = driver.session(SessionConfig.forDatabase("local"))) {
                        var result = session.run("CALL algo." + procedure + "($options)", Map.of("options", options));
                        var record = result.single(); result.consume();
                        if (procedure.equals("jaccard")) assertEquals(2L, record.get("commonNeighbors").asLong());
                        else assertEquals(1, record.get("cycle").asPath().length());
                    }
                    String assetId = UUID.randomUUID().toString();
                    String asset = "/workbench/api/graphs/local/queries/" + assetId;
                    var type = procedure.equals("jaccard") ? QueryAssets.Type.JACCARD_OPTIONS : QueryAssets.Type.CYCLE_OPTIONS;
                    var content = new QueryAssets.Content(procedure, null, "CALL algo." + procedure + "($options)",
                            Map.of("options", new QueryAssets.Parameter(type, true, json.writeValueAsString(options))));
                    http.call(server, "PUT", asset, json.writeValueAsString(Map.of("expectedRevision", 0, "mappingVersion", 1, "content", content)), true, 200);
                    var execution = http.call(server, "POST", asset + "/execute", "{\"revision\":1,\"mappingVersion\":1,\"parameters\":\"{}\"}", true, 200);
                    assertEquals(1, execution.path("rows").size());
                    String board = "/workbench/api/graphs/local/dashboards/" + UUID.randomUUID();
                    var card = new WorkbenchDocuments.Card("analysis", procedure, "local", null,
                            json.writeValueAsString(Map.of("options", options)), "table", 12, 320, assetId, 1L, null, null);
                    http.call(server, "PUT", board, json.writeValueAsString(Map.of("expectedRevision", 0, "content",
                            new WorkbenchDocuments.Dashboard("局部分析", List.of(card)))), true, 200);
                    assertEquals(execution.get("rows"), http.call(server, "POST", board + "/cards/analysis/execute", "{\"expectedRevision\":1}", true, 200).get("rows"));
                    savedAssets.add(new Saved(asset, board, options));
                }
                setup.execute("INSERT INTO relations VALUES ('conflict','a','b'),('conflict','b','c')");
                http.call(server, "POST", "/graphs/local/query", request("cycleDetection", cycle("a", "b", "c")), true, 502);
                // 失败后同一服务仍可成功执行，不泄漏额度或污染连接。
                http.call(server, "POST", "/graphs/local/query", request("jaccard", jaccard("z", "z", "OUT")), true, 200);
                http.call(server, "PUT", "/graphs/local/schema?expectedVersion=1", json.writeValueAsString(schema), true, 200);
                for (var saved : savedAssets) {
                    String stale = "{\"revision\":1,\"mappingVersion\":2,\"parameters\":\"{}\"}";
                    assertEquals("NEEDS_REPAIR", http.call(server, "POST", saved.asset() + "/inspect", stale, true, 200).path("status").asText());
                    http.call(server, "POST", saved.asset() + "/execute", stale, true, 409);
                    http.call(server, "POST", saved.board() + "/cards/analysis/execute", "{\"expectedRevision\":1}", true, 409);
                    var updated = new LinkedHashMap<>(saved.options()); updated.put("mappingVersion", 2);
                    String refreshed = json.writeValueAsString(Map.of("revision", 1, "mappingVersion", 2,
                            "parameters", json.writeValueAsString(Map.of("options", updated))));
                    assertEquals("READY", http.call(server, "POST", saved.asset() + "/inspect", refreshed, true, 200).path("status").asText());
                    assertEquals(2, http.call(server, "POST", saved.asset() + "/execute", refreshed, true, 200).path("version").asInt());
                }
            }
        });
    }

    @Test
    void procedures_compositeLargeIntAndAliasMembershipRemainNative() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            for (String table : List.of("entities", "members"))
                setup.execute("CREATE TABLE " + table + " (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL) DUPLICATE KEY(site,id)" + tail);
            setup.execute("CREATE TABLE dependencies (id BIGINT NOT NULL,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT)"
                    + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            String large = "170141183460469231731687303715884105727";
            setup.execute("INSERT INTO entities VALUES ('图:;'," + large + "),('图:;',2),('图:;',3)");
            setup.execute("INSERT INTO members VALUES ('图:;',2),('图:;',2)");
            setup.execute("INSERT INTO dependencies VALUES (1,'图:;'," + large + ",'图:;',3),(2,'图:;',2,'图:;',3),(3,'图:;',2,'图:;',3)");
            var mapping = GraphFixtures.mapping("entities", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var member = GraphFixtures.mapping("members", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var edge = GraphFixtures.mapping("dependencies", "id", "C", "P", null, null, Map.of(), null, List.of("ss", "si"), List.of("ts", "ti"));
            var schema = new Schema(Map.of("P", mapping, "C", member), Map.of("R", edge), Map.of("C", "P"));
            var a = Map.of("elementId", ElementLookup.scope("native") + GraphValue.elementId(false, "P",
                    new org.ontograph.model.GraphKey.Tuple(List.of("图:;", large))));
            var b = Map.of("elementId", ElementLookup.scope("native") + GraphValue.elementId(false, "P",
                    new org.ontograph.model.GraphKey.Tuple(List.of("图:;", "2"))));
            var c = Map.of("elementId", ElementLookup.scope("native") + GraphValue.elementId(false, "P",
                    new org.ontograph.model.GraphKey.Tuple(List.of("图:;", "3"))));
            var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "direction", "OUT", "relationshipTypes", List.of("R"),
                    "pairs", List.of(Map.of("left", a, "right", b))));
            var http = new WorkbenchDorisTest(); http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/native/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                var result = http.call(server, "POST", "/graphs/native/query", request("jaccard", options), true, 200);
                assertEquals(0, result.at("/rows/0/2").asLong(), "未进入子标签的端点不能通过别名关系展开");
                assertEquals(1, result.at("/rows/0/3").asLong(), "重复成员和平行边不放大邻居数");
                options.put("pairs", List.of(Map.of("left", Map.of("elementId", a.get("elementId"), "label", "C"), "right", b)));
                http.call(server, "POST", "/graphs/native/query", request("jaccard", options), true, 404);
                var induced = Map.of("mappingVersion", 1, "relationshipTypes", List.of("R"), "vertices", List.of(a, b, c));
                var dag = http.call(server, "POST", "/graphs/native/query", request("cycleDetection", induced), true, 200);
                assertFalse(dag.at("/rows/0/0").asBoolean());
                assertEquals(3, dag.at("/rows/0/2").size());
            }
        });
    }

    @Test
    void configuredBudgets_failWithStructuredSummaryAndRecoverWithoutChangingPool() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : java.nio.file.Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest(); http.state = state;
            try (var server = (org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext)
                    org.springframework.boot.SpringApplication.run(org.ontograph.GraphServer.class,
                            "--server.port=0", "--management.server.port=0", "--graph.bolt.enabled=false",
                            "--graph.http.username=workbench", "--graph.http.password=test-password", "--graph.state-dir=" + state,
                            "--graph.jdbc-url=" + url, "--spring.main.banner-mode=off", "--logging.level.root=WARN",
                            "--graph.local-analysis.max-pairs=1", "--graph.local-analysis.max-vertices=6",
                            "--graph.local-analysis.max-neighbors=1", "--graph.local-analysis.max-edges=1")) {
                http.call(server, "PUT", "/graphs/local/schema?expectedVersion=0",
                        GraphFixtures.read(Path.of("examples/modern/schema.json")), true, 200);
                var a = Map.of("elementId", id("person", "v1"));
                var b = Map.of("elementId", id("person", "v2"));
                var c = Map.of("elementId", id("person", "v4"));
                var pair = Map.of("left", a, "right", b);
                var normal = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "relationshipTypes", List.of("knows"),
                        "pairs", List.of(pair), "direction", "OUT"));
                var induced = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "relationshipTypes", List.of("knows"),
                        "vertices", List.of(a, b, c)));
                var neighbors = observed(http, server, "jaccard", normal, 422);
                assertEquals("similarity", neighbors.at("/query/mode").asText());
                assertEquals("ANALYSIS_NEIGHBORS", neighbors.at("/query/failure/limit/constraint").asText());
                var edges = observed(http, server, "cycleDetection", induced, 422);
                assertEquals("cycle", edges.at("/query/mode").asText());
                assertEquals("ANALYSIS_EDGES", edges.at("/query/failure/limit/constraint").asText());
                normal.put("pairs", List.of(pair, pair));
                var pairs = observed(http, server, "jaccard", normal, 422);
                assertEquals(0, pairs.at("/query/sqlExecutions").asLong());
                assertEquals("ANALYSIS_PAIRS", pairs.at("/query/failure/limit/constraint").asText());
                induced.put("vertices", Collections.nCopies(7, a));
                var vertices = observed(http, server, "cycleDetection", induced, 422);
                assertEquals(0, vertices.at("/query/sqlExecutions").asLong());
                assertEquals("ANALYSIS_VERTICES", vertices.at("/query/failure/limit/constraint").asText());
                normal.put("pairs", List.of(Map.of("left", b, "right", b)));
                assertEquals("SUCCEEDED", observed(http, server, "jaccard", normal, 200).at("/execution/state").asText());
                induced.put("vertices", List.of(a, b));
                assertEquals("SUCCEEDED", observed(http, server, "cycleDetection", induced, 200).at("/execution/state").asText());
                var registry = server.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                for (String gauge : List.of("ontograph.query.inflight", "ontograph.doris.statements.active", "ontograph.doris.cancellations.active"))
                    assertEquals(0.0, registry.get(gauge).gauge().value(), gauge);
                assertEquals(0, server.getBean(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    private JsonNode observed(WorkbenchDorisTest http,
                              org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext server,
                              String procedure, Object options, int expectedStatus) throws Exception {
        String execution = UUID.randomUUID().toString(), path = "/graphs/local/query";
        String status = "/workbench/api/graphs/local/executions/" + execution;
        http.call(server, "PUT", status, json.writeValueAsString(Map.of("path", path)), true, 200);
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path))
                .header("Authorization", http.auth).header("Content-Type", "application/json")
                .header(org.ontograph.api.execution.HttpExecutions.HEADER, execution)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(request(procedure, options))).build();
        var response = http.client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, response.statusCode(), response.body());
        var summary = http.call(server, "GET", status + "/summary", "", true, 200);
        assertEquals(expectedStatus == 200 ? "SUCCEEDED" : "FAILED", summary.at("/execution/state").asText());
        assertEquals(summary, http.call(server, "GET", status + "/summary", "", true, 200));
        return summary;
    }

    private Set<String> neighbors(List<List<String>> edges, String id, String direction) {
        var result = new HashSet<String>();
        for (var edge : edges) {
            if (!direction.equals("IN") && edge.get(0).equals(id)) result.add(edge.get(1));
            if (!direction.equals("OUT") && edge.get(1).equals(id)) result.add(edge.get(0));
        }
        return result;
    }
}
