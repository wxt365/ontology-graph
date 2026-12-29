package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;
import org.ontograph.model.GraphValue;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

/** 3B真实Doris小图验收：成本优先、平行边、不可达和全量负权校验。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class WeightedShortestPathDorisTest {
    @TempDir Path state;
    private final ObjectMapper json = new ObjectMapper();

    private static String id(String graph, long value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(graph.getBytes()) + "/"
                + GraphValue.elementId(false, "person", value);
    }

    @Test
    void dijkstra_prefersLowerCostPathAndRejectsNegativeEdgeAnywhere() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE weighted_people (id BIGINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + layout);
            setup.execute("CREATE TABLE weighted_edges (id BIGINT NOT NULL,src BIGINT NOT NULL,dst BIGINT NOT NULL,cost DECIMAL(10,2) NOT NULL) DUPLICATE KEY(id)" + layout);
            setup.execute("INSERT INTO weighted_people VALUES (1,'A'),(2,'B'),(3,'C'),(4,'D'),(5,'E')");
            setup.execute("INSERT INTO weighted_edges VALUES (1,1,3,10.00),(2,1,2,2.00),(3,2,3,3.00),(4,1,2,4.00)");
            var schema = new org.ontograph.metadata.Schema(
                    Map.of("person", GraphFixtures.mapping("weighted_people", "id", null, null, null, null, Map.of("name", "name"))),
                    Map.of("links", GraphFixtures.mapping("weighted_edges", "id", "person", "person", "src", "dst", Map.of("cost", "cost"))));
            var http = new WorkbenchDorisTest(); http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/weighted/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                JsonNode result = http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", options))), true, 200);
                assertEquals(List.of("path", "totalCost", "found", "inputDigest", "inputConsistency"),
                        json.convertValue(result.get("columns"), java.util.List.class));
                assertEquals("5", result.at("/rows/0/1").asText());
                assertTrue(result.at("/rows/0/2").asBoolean());
                assertEquals(List.of("1", "2", "3"), result.at("/rows/0/0/vertices").findValuesAsText("id"));
                assertEquals("MATERIALIZED_OBSERVATION", result.at("/rows/0/4").asText());

                var unreachable = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 4L)),
                        "target", Map.of("elementId", id("weighted", 5L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                var missing = http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", unreachable))), true, 200);
                assertFalse(missing.at("/rows/0/2").asBoolean());
                assertTrue(missing.at("/rows/0/0").isNull());

            }
            try (var server = http.startWithBolt(url)) {
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(org.ontograph.bolt.BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("weighted"))) {
                    var result = session.run("CALL algo.weightedShortestPath($options)", Map.of("options", options));
                    assertEquals("5", result.single().get("totalCost").asString());
                }
            }
            setup.execute("INSERT INTO weighted_edges VALUES (5,4,5,-1.00)");
            try (var server = http.start(url)) {
                var options = Map.of("mappingVersion", 1, "source", Map.of("elementId", id("weighted", 1L)),
                        "target", Map.of("elementId", id("weighted", 3L)), "relationshipType", "links",
                        "direction", "OUT", "weightProperty", "cost");
                assertEquals("DORIS_ERROR", http.call(server, "POST", "/graphs/weighted/query",
                        json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                                "parameters", Map.of("options", options))), true, 502).get("code").asText());
            }
        });
    }

    private String asset(int version, Map<String, Object> options) throws Exception {
        var parameter = new QueryAssets.Parameter(QueryAssets.Type.WEIGHTED_PATH_OPTIONS, true,
                json.writeValueAsString(options));
        var content = new QueryAssets.Content("最低成本", null, "CALL algo.weightedShortestPath($options)",
                Map.of("options", parameter));
        return json.writeValueAsString(Map.of("expectedRevision", version - 1, "mappingVersion", version, "content", content));
    }

    private String dashboard(int revision, String id, Map<String, Object> options) throws Exception {
        var card = new WorkbenchDocuments.Card("path", "路径", "weighted", null,
                json.writeValueAsString(Map.of("options", options)), "table", 12, 320, id, (long) revision, null, null);
        return json.writeValueAsString(Map.of("expectedRevision", revision - 1,
                "content", new WorkbenchDocuments.Dashboard("成本", List.of(card))));
    }

    @Test
    void savedPath_reopensAndRequiresExplicitRebindingAfterCostChange() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String layout = " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE points (id BIGINT NOT NULL)" + layout);
            setup.execute("CREATE TABLE links (id BIGINT NOT NULL,src BIGINT,dst BIGINT,cost INT,other INT)" + layout);
            setup.execute("INSERT INTO points VALUES (1),(2)");
            setup.execute("INSERT INTO links VALUES (1,1,2,4,9)");
            String schema = """
                {"vertices":{"person":{"catalog":"internal","database":"%s","table":"points","id":"id","properties":{}}},
                 "edges":{"links":{"catalog":"internal","database":"%s","table":"links","id":"id","from":"person","to":"person",
                 "src":"src","dst":"dst","properties":{"cost":"cost"}}}}
                """.formatted(GraphFixtures.database(), GraphFixtures.database());
            var options = new java.util.LinkedHashMap<String,Object>(Map.of("mappingVersion", 1,
                    "source", Map.of("elementId", id("weighted", 1)), "target", Map.of("elementId", id("weighted", 2)),
                    "relationshipType", "links", "direction", "OUT", "weightProperty", "cost"));
            var http = new WorkbenchDorisTest();
            http.state = state;
            String key = java.util.UUID.randomUUID().toString();
            String base = "/workbench/api/graphs/weighted/";
            String query = base + "queries/" + key;
            String board = base + "dashboards/" + java.util.UUID.randomUUID();
            String card = board + "/cards/path/execute";
            String request = "{\"revision\":1,\"mappingVersion\":1,\"parameters\":\"{}\"}";
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/weighted/schema?expectedVersion=0", schema, true, 200);
                http.call(server, "PUT", query, asset(1, options), true, 200);
                http.call(server, "PUT", board, dashboard(1, key, options), true, 200);
            }
            try (var server = http.start(url)) {
                http.call(server, "GET", query, null, true, 200);
                var result = http.call(server, "POST", query + "/execute", request, true, 200);
                assertEquals("4", result.at("/rows/0/1").asText());
                assertEquals(result.path("rows"), http.call(server, "POST", card,
                        "{\"expectedRevision\":1}", true, 200).path("rows"));
                http.call(server, "PUT", "/graphs/weighted/schema?expectedVersion=1",
                        schema.replace("\"cost\":\"cost\"", "\"cost\":\"other\""), true, 200);
                var stale = request.replace("Version\":1", "Version\":2");
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", query + "/inspect", stale, true, 200).path("status").asText());
                http.call(server, "POST", query + "/execute", stale, true, 409);
                http.call(server, "POST", card, "{\"expectedRevision\":1}", true, 409);
                options.put("mappingVersion", 2);
                http.call(server, "PUT", query, asset(2, options), true, 200);
                http.call(server, "PUT", board, dashboard(2, key, options), true, 200);
                assertEquals("9", http.call(server, "POST", card, "{\"expectedRevision\":2}", true, 200).at("/rows/0/1").asText());
                // 不发布新映射，模拟源端把成本列换成浮点数。
                setup.execute("ALTER TABLE links RENAME links_old");
                setup.execute("CREATE VIEW links AS SELECT id,src,dst,cost,CAST(other AS DOUBLE) AS other FROM links_old");
                String current = stale.replace("revision\":1", "revision\":2");
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", query + "/inspect", current, true, 200).path("status").asText());
                http.call(server, "POST", card, "{\"expectedRevision\":2}", true, 409);
            }
        });
    }

    @Test
    void exactLargeInt_compositeKeyAndAliasMembership() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String tail = " DUPLICATE KEY(site,id) DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            for (String table : List.of("points", "persons"))
                setup.execute("CREATE TABLE " + table + " (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL)" + tail);
            setup.execute("CREATE TABLE routes (id BIGINT NOT NULL,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT,cost LARGEINT)"
                    + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            String large = "170141183460469231731687303715884105727";
            setup.execute("INSERT INTO points VALUES ('图:;'," + large + "),('图:;',2),('图:;',3)");
            setup.execute("INSERT INTO persons VALUES ('图:;',2),('图:;',2)");
            // 第一条缺少子标签成员，最后一条悬空，均不属于投影。
            setup.execute("INSERT INTO routes VALUES (1,'图:;',3,'图:;',2,-1),(2,'图:;',2,'图:;',"
                    + large + "," + large + "),(3,'图:;',2,'图:;',4,-1)");
            var mapping = GraphFixtures.mapping("points", null, null, null, null, null,
                    Map.of(), List.of("site", "id"), null, null);
            var member = GraphFixtures.mapping("persons", null, null, null, null, null,
                    Map.of(), List.of("site", "id"), null, null);
            var edge = GraphFixtures.mapping("routes", "id", "C", "P", null, null,
                    Map.of("cost", "cost"), null, List.of("ss", "si"), List.of("ts", "ti"));
            var schema = new org.ontograph.metadata.Schema(Map.of("P", mapping, "C", member), Map.of("R", edge), Map.of("C", "P"));
            var scope = org.ontograph.exploration.ElementLookup.scope("native");
            String a = scope + GraphValue.elementId(false, "P", new org.ontograph.model.GraphKey.Tuple(List.of("图:;", large)));
            String b = scope + GraphValue.elementId(false, "P", new org.ontograph.model.GraphKey.Tuple(List.of("图:;", "2")));
            var options = Map.of("mappingVersion", 1, "direction", "IN", "relationshipType", "R", "weightProperty", "cost",
                    "source", Map.of("elementId", a), "target", Map.of("elementId", b, "label", "C"));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/native/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                var body = json.writeValueAsString(Map.of("cypher", "CALL algo.weightedShortestPath($options)",
                        "parameters", Map.of("options", options)));
                var result = http.call(server, "POST", "/graphs/native/query", body, true, 200);
                assertEquals(large, result.at("/rows/0/1").asText());
                assertEquals(b, result.at("/rows/0/0/edges/0/source").asText());
                assertEquals(a, result.at("/rows/0/0/edges/0/target").asText());
                setup.execute("INSERT INTO routes VALUES (2,'图:;',2,'图:;',3,0)");
                http.call(server, "POST", "/graphs/native/query", body, true, 502);
            }
        });
    }

    @Test
    void resetAndDisconnect_duringWeightLoadReleaseStatementAndPool() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE VIEW cost_people AS SELECT number AS id FROM numbers('number'='2')");
            setup.execute("CREATE VIEW slow_costs AS SELECT number AS id,number AS src,number+1 AS dst,"
                    + "CAST(SLEEP(15) AS INT) AS cost FROM numbers('number'='1')");
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.startWithBolt(url)) {
                http.call(server, "PUT", "/graphs/weighted/schema?expectedVersion=0", """
                        {"vertices":{"person":{"catalog":"internal","database":"%s","table":"cost_people","id":"id","properties":{}}},
                         "edges":{"R":{"catalog":"internal","database":"%s","table":"slow_costs","id":"id","from":"person","to":"person",
                         "src":"src","dst":"dst","properties":{"cost":"cost"}}}}
                        """.formatted(GraphFixtures.database(), GraphFixtures.database()), true, 200);
                int port = server.getBean(org.ontograph.bolt.BoltServer.class).port();
                var pool = server.getBean(com.zaxxer.hikari.HikariDataSource.class);
                var metrics = server.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                var options = Map.of("mappingVersion", 1L, "direction", "OUT", "relationshipType", "R",
                        "weightProperty", "cost", "source", Map.of("elementId", id("weighted", 0)),
                        "target", Map.of("elementId", id("weighted", 1)));
                for (boolean reset : List.of(true, false)) {
                    try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                        client.run("weighted", "CALL algo.weightedShortestPath($options)", Map.of("options", options));
                        awaitCondition(() -> {
                            try (var rows = setup.executeQuery("SHOW FULL PROCESSLIST")) {
                                while (rows.next()) {
                                    String sql = rows.getString("Info");
                                    if (sql != null && sql.contains("slow_costs") && sql.contains("DISTINCT")) return true;
                                }
                            }
                            return false;
                        });
                        if (reset) {
                            client.reset();
                            int replies = 0;
                            while (client.receive() != 0x70) assertTrue(++replies <= 3);
                        }
                    }
                    awaitCondition(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0
                            && metrics.get("ontograph.query.inflight").gauge().value() == 0
                            && metrics.get("ontograph.doris.statements.active").gauge().value() == 0
                            && metrics.get("ontograph.doris.cancellations.active").gauge().value() == 0);
                    try (var client = new org.ontograph.bolt.RawBoltClient(port)) {
                        client.run("weighted", "MATCH (n:person) RETURN count(n) AS total", Map.of());
                        assertEquals(0x70, client.receive());
                        client.pull();
                        assertEquals(0x71, client.receive());
                        assertEquals(0x70, client.receive());
                    }
                }
            }
        });
    }

    private static void awaitCondition(java.util.concurrent.Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.call()) {
            assertTrue(System.nanoTime() < deadline, "等待权重投影开始或资源归零超时");
            Thread.sleep(25);
        }
    }
}
