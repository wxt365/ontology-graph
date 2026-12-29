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
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;
import org.ontograph.workbench.WorkbenchDorisTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 画布原生身份端点与既有BFS共用实际Doris，不依赖公开业务键。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class PathExplorationDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final String a = "170141183460469231731687303715884105727", b = "-170141183460469231731687303715884105728";

    String id(String site, String value) {
        return ElementLookup.scope("example") + GraphValue.elementId(false, "P", new GraphKey.Tuple(List.of(site, value)));
    }

    String body(String start, String finish, String direction, int hops) {
        return jsonString(Map.of("mappingVersion", 1, "start", Map.of("elementId", start), "finish", Map.of("elementId", finish), "direction", direction, "maxHops", hops));
    }

    String jsonString(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    @Test
    void path_inflightCancellationAndVisitedBudget_stopWithoutPartialResultAndReleasePool() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE vertices(id INT) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
            setup.execute("INSERT INTO vertices VALUES(1),(2)");
            setup.execute("CREATE VIEW slow_path AS SELECT CAST(number AS INT) AS id,CAST(1 AS INT) AS src,CAST(2+SLEEP(15) AS INT) AS dst FROM numbers(\"number\"=\"1\")");
            setup.execute("CREATE VIEW fast_path AS SELECT CAST(number AS INT) AS id,CAST(1 AS INT) AS src,CAST(2 AS INT) AS dst FROM numbers(\"number\"=\"1\")");
            var vertex = GraphFixtures.mapping("vertices", "id", null, null, null, null, Map.of());
            var slow = GraphFixtures.mapping("slow_path", "id", "V", "V", "src", "dst", Map.of());
            var schema = new Schema(Map.of("V", vertex), Map.of("R", slow));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url); var monitor = java.sql.DriverManager.getConnection(url, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
                 var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", jsonString(schema), true, 200);
                String start = ElementLookup.scope("example") + GraphValue.elementId(false, "V", 1), finish = ElementLookup.scope("example") + GraphValue.elementId(false, "V", 2);
                var cancellation = new QueryCancellation();
                var pending = executor.submit(() -> server.getBean(GraphService.class).explorePath("example", 1, start, null, finish, null, NeighborExpansion.Direction.OUT, List.of("R"), 1, cancellation));
                try {
                    assertTrue(scan(monitor, true));
                    cancellation.cancel();
                    assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(3, java.util.concurrent.TimeUnit.SECONDS)).getCause());
                    assertTrue(scan(monitor, false));
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                } finally {
                    cancellation.cancel();
                }
                var fast = GraphFixtures.mapping("fast_path", "id", "V", "V", "src", "dst", Map.of());
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", jsonString(new Schema(Map.of("V", vertex), Map.of("R", fast))), true, 200);
                var limited = GraphServiceFixture.create(json, state, server.getBean(HikariDataSource.class), 1, server.getBean(QueryMetrics.class), TraversalLimits.DEFAULT, new ShortestPathLimits(1, 100, 10, 5000));
                assertThrows(Query.TraversalLimit.class, () -> limited.explorePath("example", 2, start, null, finish, null, NeighborExpansion.Direction.OUT, List.of("R"), 1, new QueryCancellation()));
                assertEquals(1, limited.explorePath("example", 2, start, null, start, null, NeighborExpansion.Direction.OUT, List.of("R"), 0, new QueryCancellation()).rows().size());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    private static boolean scan(java.sql.Connection db, boolean expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        do {
            boolean found = false;
            try (var statement = db.createStatement()) {
                statement.setQueryTimeout(2);
                try (var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (rows.next()) {
                        String info = rows.getString("Info");
                        if (info != null && info.contains("`slow_path` e")) found = true;
                    }
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }

    @Test
    void path_hiddenKeysAndTypedEndpoints_preserveOrderDirectionZeroHopAndMemberChecks() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            String suffix = " DISTRIBUTED BY HASH(site,id) BUCKETS 1 PROPERTIES('replication_num'='1')";
            setup.execute("CREATE TABLE people(site VARCHAR(32),id LARGEINT,name VARCHAR(32)) DUPLICATE KEY(site,id)" + suffix);
            setup.execute("INSERT INTO people VALUES ('图'," + a + ",'same'),(''," + b + ",'same'),('c',1,'c'),('d',2,'disconnected')");
            setup.execute("CREATE VIEW members AS SELECT * FROM people WHERE site='图'");
            setup.execute("CREATE TABLE rel(site VARCHAR(32),id INT,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT) UNIQUE KEY(site,id)" + suffix);
            setup.execute("INSERT INTO rel VALUES ('edge',1,'图'," + a + ",''," + b + "),('edge',2,'图'," + a + ",''," + b + "),('edge',3,'图'," + a + ",''," + b + "),('edge',4,''," + b + ",'c',1),('edge',5,'图'," + a + ",'图'," + a + ")");
            setup.execute("CREATE TABLE software(id INT,name VARCHAR(32)) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
            setup.execute("INSERT INTO software VALUES (7,'software')");
            setup.execute("CREATE VIEW mixed AS SELECT 'mixed' AS id,CAST('c' AS VARCHAR(32)) AS ss,CAST(1 AS LARGEINT) AS si,CAST(7 AS INT) AS dst");
            var p = GraphFixtures.mapping("people", null, null, null, null, null, Map.of("name", "name"), List.of("site", "id"), null, null);
            var child = GraphFixtures.mapping("members", null, null, null, null, null, Map.of("display", "name"), p.idColumns(), null, null);
            var r = GraphFixtures.mapping("rel", null, "P", "P", null, null, Map.of(), List.of("site", "id"), List.of("ss", "si"), List.of("ts", "ti"));
            var t = GraphFixtures.mapping("mixed", "id", "P", "S", null, "dst", Map.of(), null, List.of("ss", "si"), null);
            var schema = new Schema(Map.of("P", p, "C", child, "S", GraphFixtures.mapping("software", "id", null, null, null, null, Map.of("name", "name"))), Map.of("R", r, "T", t), Map.of("C", "P"));
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", jsonString(schema), true, 200);
                String path = "/workbench/api/graphs/example/exploration/path", left = id("图", a), right = id("", b);
                http.call(server, "POST", path, body(left, right, "OUT", 1), false, 401);
                var direct = http.call(server, "POST", path, body(left, right, "OUT", 1), true, 200);
                assertEquals(1, direct.at("/rows/0/1").asInt());
                assertEquals(1, direct.at("/rows/0/0/edges").size());
                assertEquals(left, direct.at("/rows/0/0/edges/0/source").asText());
                assertEquals(right, direct.at("/rows/0/0/edges/0/target").asText());
                assertFalse(direct.at("/rows/0/0/vertices/0/properties").has("id"));
                var reverse = http.call(server, "POST", path, body(right, left, "IN", 1), true, 200);
                assertEquals(right, reverse.at("/rows/0/0/vertices/0/elementId").asText());
                assertEquals(left, reverse.at("/rows/0/0/vertices/1/elementId").asText());
                assertEquals(left, reverse.at("/rows/0/0/edges/0/source").asText());
                assertEquals(right, reverse.at("/rows/0/0/edges/0/target").asText());
                assertTrue(http.call(server, "POST", path, body(right, left, "OUT", 3), true, 200).get("rows").isEmpty());
                String app = ElementLookup.scope("example") + GraphValue.elementId(false, "S", 7);
                assertTrue(http.call(server, "POST", path, body(left, app, "OUT", 2), true, 200).get("rows").isEmpty());
                var mixed = http.call(server, "POST", path, body(left, app, "OUT", 3), true, 200);
                assertEquals(3, mixed.at("/rows/0/1").asInt());
                assertEquals(4, mixed.at("/rows/0/0/vertices").size());
                assertEquals(app, mixed.at("/rows/0/0/vertices/3/elementId").asText());
                String zero = jsonString(Map.of("mappingVersion", 1, "start", Map.of("elementId", left, "label", "C"), "finish", Map.of("elementId", left, "label", "P"), "direction", "BOTH", "maxHops", 0));
                var same = http.call(server, "POST", path, zero, true, 200);
                assertEquals(0, same.at("/rows/0/1").asInt());
                assertEquals(1, same.at("/rows/0/0/vertices").size());
                assertEquals("[\"C\",\"P\"]", same.at("/rows/0/0/vertices/0/labels").toString());
                http.call(server, "POST", path, zero.replace(left, right), true, 404);
                http.call(server, "POST", path, body(left, id("missing", "1"), "OUT", 3), true, 404);
                for (String invalid : List.of("null", "{}", body(left, right, "OUT", 1).replace("\"OUT\"", "0"), body(left, right, "OUT", -1), body(left, right, "OUT", 1).replace("\"maxHops\":1", "\"maxHops\":\"1\""), body(left, right, "OUT", 1).replace("\"start\":{", "\"start\":{\"unknown\":1,")))
                    http.call(server, "POST", path, invalid, true, 400);
                http.call(server, "POST", path, " ".repeat(1024 * 1024 + 1), true, 413);
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", jsonString(schema), true, 200);
                assertEquals("VERSION_CONFLICT", http.call(server, "POST", path, body(left, right, "OUT", 1), true, 409).get("code").asText());
                var disconnected = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 2, "start", Map.of("elementId", left), "finish", Map.of("elementId", id("d", "2")), "direction", "BOTH", "maxHops", 5));
                assertTrue(http.call(server, "POST", path, jsonString(disconnected), true, 200).get("rows").isEmpty());
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=2", jsonString(new Schema(schema.vertices(), Map.of(), schema.identityLabels())), true, 200);
                assertEquals(0, http.call(server, "POST", path, body(left, left, "OUT", 0).replace("\"mappingVersion\":1", "\"mappingVersion\":3"), true, 200).at("/rows/0/1").asInt());
                assertTrue(http.call(server, "POST", path, body(left, right, "OUT", 3).replace("\"mappingVersion\":1", "\"mappingVersion\":3"), true, 200).get("rows").isEmpty());
                setup.execute("INSERT INTO people VALUES ('图'," + a + ",'duplicate')");
                assertEquals("DORIS_ERROR", http.call(server, "POST", path, body(left, right, "OUT", 1).replace("\"mappingVersion\":1", "\"mappingVersion\":3"), true, 502).get("code").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }
}
