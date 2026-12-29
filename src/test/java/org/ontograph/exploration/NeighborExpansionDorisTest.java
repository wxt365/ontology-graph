package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchDorisTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 小规模原生键分页与方向语义验证，限定随机测试库，不执行持续负载或FE演练。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class NeighborExpansionDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final String a = "170141183460469231731687303715884105727", b = "-170141183460469231731687303715884105728";

    @Test
    void neighbors_cancelDuringEdgeScan_releasesConnectionAndStopsDorisQuery() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE vertices(id INT) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
            setup.execute("INSERT INTO vertices VALUES (1),(2)");
            setup.execute("CREATE VIEW slow_rel AS SELECT CAST(number AS INT) AS id,CAST(1 AS INT) AS src,CAST(2 AS INT) AS dst,SLEEP(15) AS wait FROM numbers(\"number\"=\"1\")");
            var http = new WorkbenchDorisTest();
            http.state = state;
            var schema = new Schema(Map.of("V", GraphFixtures.mapping("vertices", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("slow_rel", "id", "V", "V", "src", "dst", Map.of("wait", "wait"))));
            try (var server = http.start(url); var monitor = java.sql.DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
                 var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = ElementLookup.scope("example") + GraphValue.elementId(false, "V", 1);
                var cancel = new QueryCancellation();
                var pending = executor.submit(() -> server.getBean(GraphService.class).neighbors("example", 1, id, null, NeighborExpansion.Direction.OUT, List.of("R"), 2, null, cancel));
                try {
                    assertTrue(scan(monitor, true));
                    cancel.cancel();
                    assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(3, java.util.concurrent.TimeUnit.SECONDS)).getCause());
                    assertTrue(scan(monitor, false));
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                } finally {
                    cancel.cancel();
                }
            }
        });
    }

    private static boolean scan(java.sql.Connection monitor, boolean expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        do {
            boolean found = false;
            try (var statement = monitor.createStatement()) {
                statement.setQueryTimeout(2);
                try (var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (rows.next()) {
                        String info = rows.getString("Info");
                        if (info != null && info.contains("`slow_rel` e")) found = true;
                    }
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }

    @Test
    void neighbors_parallelCompositePagesAndMixedTypes_preserveSelfLoopsDirectionAndCursorBinding() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String suffix = " DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES('replication_num'='1')";
            setup.execute("CREATE TABLE people(site VARCHAR(32),id LARGEINT,name VARCHAR(32)) DUPLICATE KEY(site,id)" + suffix);
            setup.execute("INSERT INTO people VALUES ('图'," + a + ",'a'),(''," + b + ",'b')");
            setup.execute("CREATE VIEW child AS SELECT * FROM people WHERE name='a'");
            setup.execute("CREATE TABLE rel(site VARCHAR(32),id INT,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT) DUPLICATE KEY(site,id)" + suffix);
            for (int i : List.of(2, 10, 11))
                setup.execute("INSERT INTO rel VALUES ('edge'," + i + ",'图'," + a + ",''," + b + ")");
            setup.execute("CREATE TABLE software(id INT,name VARCHAR(32)) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
            setup.execute("INSERT INTO software VALUES (1,'s')");
            setup.execute("CREATE VIEW mixed AS SELECT 's-edge' AS id,CAST('图' AS VARCHAR(32)) AS ss,CAST('" + a + "' AS LARGEINT) AS si,CAST(1 AS INT) AS ti");
            var person = GraphFixtures.mapping("people", null, null, null, null, null, Map.of("name", "name"), List.of("site", "id"), null, null);
            var child = GraphFixtures.mapping("child", null, null, null, null, null, person.properties(), person.idColumns(), null, null);
            var edge = GraphFixtures.mapping("rel", null, "P", "P", null, null, Map.of(), List.of("site", "id"), List.of("ss", "si"), List.of("ts", "ti"));
            var mixed = GraphFixtures.mapping("mixed", "id", "P", "S", null, "ti", Map.of(), null, List.of("ss", "si"), null);
            var schema = new Schema(Map.of("P", person, "C", child, "S", GraphFixtures.mapping("software", "id", null, null, null, null, Map.of("name", "name"))), Map.of("R", edge, "SRel", mixed), Map.of("C", "P"));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", json.writeValueAsString(schema), true, 200);
                String id = http.call(server, "POST", "/graphs/example/query", "{\"cypher\":\"MATCH (n:P) WHERE n.name='a' RETURN n\"}", true, 200).at("/rows/0/0/elementId").asText();
                String path = "/workbench/api/graphs/example/exploration/neighbors";
                var body = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "elementId", id, "direction", "OUT", "relationshipTypes", List.of("R"), "limit", 2));
                http.call(server, "POST", path, json.writeValueAsString(body), false, 401);
                var first = http.call(server, "POST", path, json.writeValueAsString(body), true, 200);
                assertEquals(2, first.get("edges").asInt());
                assertEquals(1, first.get("neighbors").asInt());
                assertTrue(first.at("/result/rows/0/1/id").asText().endsWith("1:2"));
                assertTrue(first.at("/result/rows/1/1/id").asText().endsWith("2:10"));
                String cursor = first.get("nextCursor").asText();
                body.put("cursor", cursor);
                var last = http.call(server, "POST", path, json.writeValueAsString(body), true, 200);
                assertEquals(1, last.get("edges").asInt());
                assertTrue(last.get("nextCursor").isNull());
                assertTrue(last.at("/result/rows/0/1/id").asText().endsWith("2:11"));
                body.put("direction", "BOTH");
                http.call(server, "POST", path, json.writeValueAsString(body), true, 400);
                body.put("direction", "OUT");
                body.put("cursor", cursor + "=");
                http.call(server, "POST", path, json.writeValueAsString(body), true, 400);
                body.remove("cursor");
                for (String invalid : List.of("null", "{}", json.writeValueAsString(body).replace("\"OUT\"", "0")))
                    http.call(server, "POST", path, invalid, true, 400);
                setup.execute("INSERT INTO rel VALUES ('edge',42,'图'," + a + ",'图'," + a + "),('edge',43,''," + b + ",'图'," + a + "),('edge',44,'图'," + a + ",'absent',1)");
                body.put("limit", 100);
                for (var entry : Map.of("OUT", 4, "IN", 2, "BOTH", 5).entrySet()) {
                    body.put("direction", entry.getKey());
                    var page = http.call(server, "POST", path, json.writeValueAsString(body), true, 200);
                    assertEquals(entry.getValue(), page.get("edges").asInt());
                    assertTrue(page.get("nextCursor").isNull());
                    var identities = new HashSet<String>();
                    for (var row : page.at("/result/rows")) {
                        assertTrue(identities.add(row.get(1).get("elementId").asText()));
                        String src = row.get(1).get("source").asText(), dst = row.get(1).get("target").asText();
                        if (entry.getKey().equals("OUT")) assertEquals(id, src);
                        if (entry.getKey().equals("IN")) assertEquals(id, dst);
                    }
                }
                body.remove("relationshipTypes");
                body.put("direction", "BOTH");
                body.put("label", "C");
                var all = http.call(server, "POST", path, json.writeValueAsString(body), true, 200);
                assertEquals(6, all.get("edges").asInt());
                assertEquals(3, all.get("neighbors").asInt());
                for (var row : all.at("/result/rows"))
                    assertEquals("[\"C\",\"P\"]", row.get(0).get("labels").toString());
                var outside = new LinkedHashMap<>(body);
                outside.put("elementId", ElementLookup.scope("example") + GraphValue.elementId(false, "P", new GraphKey.Tuple(List.of("", b))));
                http.call(server, "POST", path, json.writeValueAsString(outside), true, 404);
                var cancelled = new QueryCancellation();
                cancelled.cancel();
                assertThrows(QueryCancellation.Cancelled.class, () -> server.getBean(GraphService.class).neighbors("example", 1, id, null, NeighborExpansion.Direction.OUT, List.of("R"), 2, null, cancelled));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", json.writeValueAsString(schema), true, 200);
                assertEquals("VERSION_CONFLICT", http.call(server, "POST", path, json.writeValueAsString(body), true, 409).get("code").asText());
                setup.execute("INSERT INTO rel VALUES ('edge',2,'图'," + a + ",''," + b + ")");
                body.put("mappingVersion", 2);
                assertEquals("DORIS_ERROR", http.call(server, "POST", path, json.writeValueAsString(body), true, 502).get("code").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
