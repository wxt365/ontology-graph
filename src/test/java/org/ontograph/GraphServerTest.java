package org.ontograph;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.bolt.BoltServer;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.DorisHealthIndicator;

import static org.junit.jupiter.api.Assertions.*;

public @EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class GraphServerTest {
    private final ObjectMapper json = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;

    private record TrailEdge(String id, String source, String target) {
    }

    private record ExpectedTrail(List<String> vertices, List<String> edges) {
    }

    @Test
    void query_variableFrontier_preservesTrailsDirectionCyclesFilteringAndDriverGraphValues() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO people VALUES ('v7','tail',31),('v8','leaf',NULL)");
            setup.execute("INSERT INTO knows VALUES ('loop','v1','v1',0.7),('parallel','v1','v4',0.9),"
                    + "('back','v4','v1',1),('deep1','v4','v6',1),('deep2','v6','v7',1),('deep3','v7','v8',1),"
                    + "('dangling','v8','missing',1)");
            var edges = List.of(new TrailEdge("e7", "v1", "v2"), new TrailEdge("e8", "v1", "v4"),
                    new TrailEdge("loop", "v1", "v1"), new TrailEdge("parallel", "v1", "v4"),
                    new TrailEdge("back", "v4", "v1"), new TrailEdge("deep1", "v4", "v6"),
                    new TrailEdge("deep2", "v6", "v7"), new TrailEdge("deep3", "v7", "v8"));
            String mapping = GraphFixtures.read(Path.of("examples/modern/schema.json"));
            try (var server = start(url)) {
                request(server, "PUT", "modern/schema?expectedVersion=0", mapping, 200);
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    String pattern = direction.equals("IN") ? "<-[r:knows*0..4]-" : direction.equals("OUT") ? "-[r:knows*0..4]->" : "-[r:knows*0..4]-";
                    String query = "MATCH p=(a:person {name:'marko'})" + pattern + "(b:person) RETURN p,r,length(p) AS hops";
                    var actual = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", query)), 200).get("rows");
                    var expected = new ArrayList<ExpectedTrail>();
                    expectedTrails("v1", direction, 4, edges, new ArrayList<>(List.of("v1")), new ArrayList<>(), expected);
                    assertEquals(expected.size(), actual.size(), direction);
                    var signatures = new HashSet<ExpectedTrail>();
                    var expectedEdges = new HashMap<String, TrailEdge>();
                    edges.forEach(edge -> expectedEdges.put(edge.id, edge));
                    for (var row : actual) {
                        var path = row.get(0);
                        var list = row.get(1);
                        var vertices = new ArrayList<String>();
                        var trail = new ArrayList<String>();
                        var identities = new HashMap<String, String>();
                        path.get("vertices").forEach(vertex -> {
                            vertices.add(vertex.get("id").asText());
                            identities.put(vertex.get("id").asText(), vertex.get("elementId").asText());
                        });
                        for (int i = 0; i < path.get("edges").size(); i++) {
                            var edge = path.get("edges").get(i);
                            trail.add(edge.get("id").asText());
                            var source = expectedEdges.get(edge.get("id").asText());
                            assertEquals(identities.get(source.source), edge.get("source").asText());
                            assertEquals(identities.get(source.target), edge.get("target").asText());
                            assertEquals(edge.get("elementId"), list.get(i).get("elementId"));
                        }
                        assertEquals(trail.size(), new HashSet<>(trail).size(), "同一路径不能复用边");
                        assertEquals(trail.size(), row.get(2).asInt());
                        signatures.add(new ExpectedTrail(vertices, trail));
                    }
                    assertEquals(new HashSet<>(expected), signatures, direction);
                }
                String leaf = "MATCH p=(a:person)-[r:knows*1..4]->(b:person) WHERE a.name=$name AND b.name='leaf' "
                        + "RETURN p,r,length(p) AS hops ORDER BY hops";
                var actual = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", leaf, "parameters", Map.of("name", "marko"))), 200);
                assertEquals(2, actual.get("rows").size(), "终点条件不能过滤掉 josh/peter/tail 中间节点");
                assertEquals(4, actual.at("/rows/0/2").asInt());
                String weighted = "MATCH p=(a:person {name:'marko'})-[r:knows*1..4 {weight:1}]->(b:person {name:'leaf'}) RETURN count(p)";
                assertEquals(1, request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", weighted)), 200).at("/rows/0/0").asInt());
                String counts = "MATCH p=(a:person)-[r:knows*1]-(b:person) RETURN count(p),count(DISTINCT p),count(DISTINCT r),count(DISTINCT b)";
                assertEquals(json.readTree("[15,15,8,6]"), request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", counts)), 200).at("/rows/0"));
                String empty = "MATCH p=(a:person {name:'absent'})-[r:knows*0..4]->(b:person) RETURN count(p),count(DISTINCT r)";
                assertEquals(json.readTree("[0,0]"), request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", empty)), 200).at("/rows/0"));
                String zero = "MATCH p=(a:person)-[r:knows*0]->(b:person) RETURN count(p),count(DISTINCT r)";
                assertEquals(json.readTree("[6,1]"), request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", zero)), 200).at("/rows/0"));
                String page = "MATCH p=(a:person {name:'marko'})-[:knows*1..4]->(b:person) RETURN DISTINCT b.name AS name ORDER BY name SKIP 1 LIMIT 2";
                assertEquals(json.readTree("[[\"leaf\"],[\"marko\"]]"), request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", page)), 200).get("rows"));
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    var rows = session.run(leaf, Map.of("name", "marko")).list();
                    assertEquals(2, rows.size());
                    var path = rows.getFirst().get("p").asPath();
                    assertEquals(4, path.length());
                    assertEquals("marko", path.start().get("name").asString());
                    assertEquals("leaf", path.end().get("name").asString());
                    assertEquals(actual.at("/rows/0/0/vertices/0/elementId").asText(), path.start().elementId());
                    var relationships = rows.getFirst().get("r").asList(value -> value.asRelationship());
                    assertEquals(4, relationships.size());
                    assertEquals(path.start().elementId(), relationships.getFirst().startNodeElementId());
                    var zeroPath = session.run("MATCH p=(a:person {name:'marko'})-[r:knows*0]->(b:person) RETURN p,r").single();
                    assertEquals(0, zeroPath.get("p").asPath().length());
                    assertTrue(zeroPath.get("r").asList().isEmpty());
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var limited = start(url, "--graph.traversal.max-matches=1")) {
                String query = "MATCH p=(a:person {name:'marko'})-[:knows*1..4]->(b:person) RETURN count(p)";
                assertEquals("TRAVERSAL_LIMIT", request(limited, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", query)), 422).get("code").asText());
                assertEquals(6, request(limited, "POST", "modern/query", "{\"cypher\":\"MATCH (n:person) RETURN count(*)\"}", 200).at("/rows/0/0").asInt());
                assertEquals(0, limited.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    /**
     * 测试侧穷举小图的边不重复 DFS，与产品的分层 SQL 批次执行相互独立。
     */
    private static void expectedTrails(String current, String direction, int max, List<TrailEdge> edges,
                                       List<String> vertices, List<String> trail, List<ExpectedTrail> result) {
        result.add(new ExpectedTrail(List.copyOf(vertices), List.copyOf(trail)));
        if (trail.size() == max) return;
        for (var edge : edges) {
            if (trail.contains(edge.id)) continue;
            String target = !direction.equals("IN") && edge.source.equals(current) ? edge.target
                    : !direction.equals("OUT") && edge.target.equals(current) ? edge.source : null;
            if (target == null) continue;
            vertices.add(target);
            trail.add(edge.id);
            expectedTrails(target, direction, max, edges, vertices, trail, result);
            trail.removeLast();
            vertices.removeLast();
        }
    }

    @Test
    void query_variableFrontier_largeIntIdentity_remainsExactAcrossBatchesAndMaterialization() throws Exception {
        withDatabase((url, setup) -> {
            String properties = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE big_vertex (id LARGEINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + properties);
            setup.execute("CREATE TABLE big_edge (id BIGINT NOT NULL,src LARGEINT,dst LARGEINT) UNIQUE KEY(id)" + properties);
            setup.execute("INSERT INTO big_vertex VALUES (9223372036854775808,'a'),(9223372036854775809,'b'),(9223372036854775810,'c')");
            setup.execute("INSERT INTO big_edge VALUES (1,9223372036854775808,9223372036854775809),(2,9223372036854775809,9223372036854775810)");
            var mapping = new Schema(Map.of("N", GraphFixtures.mapping("big_vertex", "id", null, null, null, null, Map.of("name", "name"))),
                    Map.of("R", GraphFixtures.mapping("big_edge", "id", "N", "N", "src", "dst", Map.of())));
            try (var server = start(url, "--graph.traversal.batch-size=1")) {
                request(server, "PUT", "numbers/schema?expectedVersion=0", json.writeValueAsString(mapping), 200);
                String query = "MATCH p=(a:N {name:'a'})-[:R*2]->(b:N) RETURN p,b.name";
                var rows = request(server, "POST", "numbers/query", json.writeValueAsString(Map.of("cypher", query)), 200).get("rows");
                assertEquals(1, rows.size());
                assertEquals("c", rows.at("/0/1").asText());
                assertEquals("9223372036854775808", rows.at("/0/0/vertices/0/id").asText());
                assertEquals("9223372036854775809", rows.at("/0/0/vertices/1/id").asText());
                assertEquals("9223372036854775810", rows.at("/0/0/vertices/2/id").asText());
            }
        });
    }

    @Test
    void query_mixedFrontier_preservesSegmentBindingsCrossLabelIdentityAndWholePathUniqueness() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO software VALUES ('v1','same-id','rust')");
            setup.execute("INSERT INTO created VALUES ('e8','v4','v1',0.8)");
            setup.execute("INSERT INTO knows VALUES ('back','v4','v1',1),('deep','v4','v6',1),('tail','v6','v2',1),('close','v2','v1',1)");
            var edges = List.of(new TrailEdge("e7", "v1", "v2"), new TrailEdge("e8", "v1", "v4"),
                    new TrailEdge("back", "v4", "v1"), new TrailEdge("deep", "v4", "v6"),
                    new TrailEdge("tail", "v6", "v2"), new TrailEdge("close", "v2", "v1"));
            try (var server = start(url, "--graph.traversal.batch-size=1")) {
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                String mixed = "MATCH p=(a:person {name:'marko'})-[r:knows*0..2]->(b:person {name:'josh'})"
                        + "-[e:created]->(c:software) WHERE e.weight >= 0.4 RETURN p,r,e,b,c,length(p) AS hops ORDER BY c.name";
                var rows = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", mixed)), 200).get("rows");
                assertEquals(3, rows.size());
                assertEquals(List.of("lop", "ripple", "same-id"), java.util.stream.StreamSupport.stream(rows.spliterator(), false)
                        .map(row -> row.get(4).get("properties").get("name").asText()).toList());
                for (var row : rows) {
                    assertEquals(2, row.get(5).asInt());
                    assertEquals(1, row.get(1).size());
                    assertEquals("josh", row.at("/3/properties/name").asText());
                    assertEquals(row.get(2).get("elementId"), row.at("/0/edges/1/elementId"));
                    assertEquals(row.get(4).get("elementId"), row.at("/0/vertices/2/elementId"));
                }
                var sameId = rows.get(2);
                assertEquals("v1", sameId.at("/0/vertices/0/id").asText());
                assertEquals("v1", sameId.at("/0/vertices/2/id").asText());
                assertNotEquals(sameId.at("/0/vertices/0/elementId"), sameId.at("/0/vertices/2/elementId"));
                assertEquals("e8", sameId.at("/0/edges/0/id").asText());
                assertEquals("e8", sameId.at("/0/edges/1/id").asText());
                assertNotEquals(sameId.at("/0/edges/0/elementId"), sameId.at("/0/edges/1/elementId"));

                // 固定首段 + 变长尾段的完整路径应等于独立 DFS 的 1..3 跳结果，且 r 不包含首段。
                var oracle = new ArrayList<ExpectedTrail>();
                expectedTrails("v1", "BOTH", 3, edges, new ArrayList<>(List.of("v1")), new ArrayList<>(), oracle);
                String fixedFirst = "MATCH p=(a:person {name:'marko'})-[e:knows]-(b:person)-[r:knows*0..2]-(c:person) RETURN p,e,r";
                var actual = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", fixedFirst)), 200).get("rows");
                var signatures = new HashSet<ExpectedTrail>();
                for (var row : actual) {
                    var vertices = new ArrayList<String>();
                    var trail = new ArrayList<String>();
                    row.at("/0/vertices").forEach(vertex -> vertices.add(vertex.get("id").asText()));
                    row.at("/0/edges").forEach(edge -> trail.add(edge.get("id").asText()));
                    assertEquals(trail.size(), new HashSet<>(trail).size(), "不能跨段复用边");
                    assertEquals(trail.getFirst(), row.at("/1/id").asText());
                    assertEquals(trail.subList(1, trail.size()), java.util.stream.StreamSupport.stream(row.get(2).spliterator(), false)
                            .map(edge -> edge.get("id").asText()).toList());
                    signatures.add(new ExpectedTrail(vertices, trail));
                }
                var expected = oracle.stream().filter(path -> !path.edges.isEmpty()).toList();
                assertEquals(expected.size(), actual.size());
                assertEquals(new HashSet<>(expected), signatures);

                String reverse = "MATCH p=(a:software {name:'lop'})-[e:created]-(b:person {name:'josh'})"
                        + "<-[r:knows*1..2]-(c:person {name:'marko'}) RETURN p,e,r";
                var reversed = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", reverse)), 200).get("rows");
                assertEquals(1, reversed.size());
                assertEquals("lop", reversed.at("/0/0/vertices/0/properties/name").asText());
                assertEquals(reversed.at("/0/0/vertices/1/elementId"), reversed.at("/0/1/source"));
                String noMatch = mixed.replace("name:'marko'", "name:'missing'");
                String empty = noMatch.substring(0, noMatch.indexOf("RETURN")) + "RETURN count(p),count(DISTINCT r),sum(e.weight)";
                var emptyRow = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", empty)), 200).at("/rows/0");
                assertEquals(0, emptyRow.get(0).asLong());
                assertEquals(0, emptyRow.get(1).asLong());
                assertTrue(emptyRow.get(2).isNumber());
                assertEquals(0, emptyRow.get(2).decimalValue().compareTo(java.math.BigDecimal.ZERO));

                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    var record = session.run(mixed).list().get(2);
                    assertEquals(2, record.get("p").asPath().length());
                    assertEquals(1, record.get("r").asList(value -> value.asRelationship()).size());
                    assertEquals("created", record.get("e").asRelationship().type());
                    assertEquals("same-id", record.get("c").asNode().get("name").asString());
                    // 四跳固定单链也走 Frontier，避免为深链生成不断增长的邻接 JOIN。
                    String deep = "MATCH p=(a:person {name:'marko'})-[:knows]->(b:person)-[:knows]->(c:person)"
                            + "-[:knows]->(d:person)-[:knows]->(e:person) RETURN p,length(p) AS hops";
                    var deepRows = session.run(deep).list();
                    assertFalse(deepRows.isEmpty());
                    for (var row : deepRows) {
                        assertEquals(4, row.get("p").asPath().length());
                        assertEquals(4, row.get("hops").asInt());
                    }
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_multipleVariableSegments_countsMatchesButDeduplicatesIdenticalWholePaths() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO knows VALUES ('back','v4','v1',1),('deep','v4','v6',1)");
            var edges = List.of(new TrailEdge("e7", "v1", "v2"), new TrailEdge("e8", "v1", "v4"),
                    new TrailEdge("back", "v4", "v1"), new TrailEdge("deep", "v4", "v6"));
            var oracle = new ArrayList<ExpectedTrail>();
            expectedTrails("v1", "OUT", 4, edges, new ArrayList<>(List.of("v1")), new ArrayList<>(), oracle);
            long matches = 0;
            var left = new HashSet<List<String>>();
            var right = new HashSet<List<String>>();
            for (var path : oracle)
                for (int split = 0; split <= path.edges.size(); split++) {
                    if (split > 2 || path.edges.size() - split > 2) continue;
                    matches++;
                    left.add(path.edges.subList(0, split));
                    right.add(path.edges.subList(split, path.edges.size()));
                }
            try (var server = start(url)) {
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                String pattern = "MATCH p=(a:person {name:'marko'})-[r:knows*0..2]->(b:person)-[s:knows*0..2]->(c:person) ";
                String query = pattern + "RETURN count(p),count(DISTINCT p),count(DISTINCT r),count(DISTINCT s)";
                var counts = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", query)), 200).at("/rows/0");
                assertEquals(matches, counts.get(0).asLong());
                assertEquals(oracle.size(), counts.get(1).asInt());
                assertEquals(left.size(), counts.get(2).asInt());
                assertEquals(right.size(), counts.get(3).asInt());
                assertTrue(matches > oracle.size(), "该夹具必须包含同一路径的不同合法切分");
                var distinct = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", pattern + "RETURN DISTINCT p")), 200).get("rows");
                assertEquals(oracle.size(), distinct.size());
                String zeroMiddle = "MATCH p=(a:person {name:'marko'})-[e:knows]->(b:person)-[r:knows*0]->(c:person)"
                        + "-[f:created]->(d:software) RETURN p,r,b.name,c.name,length(p) AS hops ORDER BY d.name";
                var zero = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", zeroMiddle)), 200).get("rows");
                assertEquals(2, zero.size());
                for (var row : zero) {
                    assertEquals(0, row.get(1).size());
                    assertEquals(row.get(2), row.get(3));
                    assertEquals(2, row.get(4).asInt());
                }
                String empty = pattern.replace("name:'marko'", "name:'missing'") + "RETURN count(p),count(DISTINCT r),count(DISTINCT s)";
                assertEquals(json.readTree("[0,0,0]"), request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", empty)), 200).at("/rows/0"));
            }
        });
    }

    @Test
    void query_booleanListsAggregatesDistinctAndPaging_executeThroughRestAndBolt() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO people VALUES ('null1','nullable',NULL)");
            setup.execute("INSERT INTO knows VALUES ('parallel','v1','v4',1.0)");
            try (var server = start(url)) {
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                var cases = List.of(
                        List.of("MATCH (n:person {name:'marko'}) WHERE n.age=29 OR n.age IS NULL RETURN n.name", "[[\"marko\"]]"),
                        List.of("MATCH (n:person) WHERE NOT n.age > 30 RETURN n.name ORDER BY n.name", "[[\"marko\"],[\"vadas\"]]"),
                        List.of("MATCH (n:person) WHERE n.age IS NULL OR n.age >= 35 RETURN n.name ORDER BY n.name", "[[\"nullable\"],[\"peter\"]]"),
                        List.of("MATCH (n:person) WHERE n.name IN [] RETURN count(*)", "[[0]]"),
                        List.of("MATCH (n:person) WHERE NOT n.age IN [] RETURN count(*)", "[[5]]"),
                        List.of("MATCH (:person {name:'marko'})-[:knows]->(n:person) RETURN DISTINCT n.name AS name ORDER BY name SKIP 1 LIMIT 1", "[[\"vadas\"]]"),
                        List.of("MATCH (n:person) RETURN count(*),count(n.age),count(DISTINCT n.age),avg(n.age),min(n.age),max(n.age),sum(n.age)", "[[5,4,4,30.75,27,35,123]]"),
                        List.of("MATCH (n:person) RETURN min(DISTINCT n.age),max(DISTINCT n.age)", "[[27,35]]"),
                        List.of("MATCH (n:person {name:'nullable'}) RETURN avg(n.age),min(n.age),max(n.age),sum(n.age),count(n.age)", "[[null,null,null,0,0]]"),
                        List.of("MATCH (:person {name:'marko'})-[r:knows]->(:person) RETURN sum(DISTINCT r.weight),avg(DISTINCT r.weight)", "[[1.5,0.75]]")
                );
                for (var test : cases) {
                    var actual = request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher", test.get(0))), 200).get("rows");
                    // 数值 JDBC 类型可因聚合而变化，比较规范化数值，另精确比较 null、字符串与行序。
                    assertEquals(json.readTree(test.get(1)), json.readTree(actual.toString()), test.get(0));
                }
                String cypher = "MATCH (n:person) WHERE NOT (n.age IS NULL) AND (n.name IN $names OR n.age >= $age) RETURN n.name ORDER BY n.name";
                var parameters = Map.<String, Object>of("names", List.of("vadas"), "age", 32);
                assertEquals(2, request(server, "POST", "modern/query", json.writeValueAsString(Map.of("cypher",
                        "MATCH (:person {name:'marko'})-[:knows]->(n:person) RETURN DISTINCT n")), 200).get("rows").size());
                assertEquals(json.readTree("[[\"josh\"],[\"peter\"],[\"vadas\"]]"), request(server, "POST", "modern/query",
                        json.writeValueAsString(Map.of("cypher", cypher, "parameters", parameters)), 200).get("rows"));
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    assertEquals(List.of("josh", "peter", "vadas"), session.run(cypher, parameters).list(row -> row.get(0).asString()));
                    assertEquals(0, session.run("MATCH (n:person) WHERE n.name IN $names RETURN count(*)", Map.of("names", List.of())).single().get(0).asInt());
                    assertThrows(ClientException.class, () -> session.run(cypher, Map.of("names", List.of(List.of("vadas")), "age", 32)).consume());
                    assertEquals(5, session.run("MATCH (n:person) RETURN count(*)").single().get(0).asInt());
                }
            }
        });
    }

    @Test
    void fault_disconnectedDorisSessions_releaseResourcesAndRecoverRestBoltAndReadiness() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            try (var proxy = new FaultProxy(url); var server = startThroughProxy(proxy.jdbcUrl(url))) {
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                var pool = server.getBean(HikariDataSource.class);
                int managementPort = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    assertEquals(4, session.run("MATCH (n:person) RETURN n.name").list().size());
                    proxy.mode(FaultProxy.Mode.DISCONNECT);
                    assertEquals("DORIS_ERROR", request(server, "POST", "modern/query",
                            "{\"cypher\":\"MATCH (n:person) RETURN n.name\"}", 502).get("code").asText());
                    assertThrows(org.neo4j.driver.exceptions.Neo4jException.class,
                            () -> session.run("MATCH (n:person) RETURN n.name").consume());
                    management(managementPort, "/actuator/health/readiness", 503);
                    management(managementPort, "/actuator/health/liveness", 200);
                    assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                    var registry = server.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                    assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
                    assertEquals(2, registry.get("ontograph.query.duration").tag("outcome", "doris_error").timer().count());
                    proxy.mode(FaultProxy.Mode.PASS);
                    awaitFaultRecovery(() -> server.getBean(DorisHealthIndicator.class).health().getStatus()
                            .equals(org.springframework.boot.actuate.health.Status.UP), 10000);
                    management(managementPort, "/actuator/health/readiness", 200);
                    assertEquals(4, request(server, "POST", "modern/query",
                            "{\"cypher\":\"MATCH (n:person) RETURN n.name\"}", 200).get("rows").size());
                    assertEquals(4, session.run("MATCH (n:person) RETURN n.name").list().size());
                    assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                }
            }
        });
    }

    @Test
    void fault_blackholedQueryAndCancellation_finishWithinNetworkDeadlineAndRecover() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            String marker = "fault_sleep_" + UUID.randomUUID().toString().replace("-", "");
            setup.execute("CREATE VIEW " + marker + " AS SELECT person_id,full_name,age+CAST(SLEEP(15) AS INT) AS age FROM people");
            var mapping = (ObjectNode) json.readTree(GraphFixtures.read(Path.of("examples/modern/schema.json")));
            ((ObjectNode) mapping.at("/vertices/person")).put("table", marker);
            var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(QueryCancellation.class);
            var errors = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
            errors.list = new java.util.concurrent.CopyOnWriteArrayList<>();
            try (var proxy = new FaultProxy(url); var server = startThroughProxy(proxy.jdbcUrl(url))) {
                // Spring 启动会重新配置日志，采集器必须在上下文初始化完成后挂载。
                errors.start();
                logger.addAppender(errors);
                request(server, "PUT", "modern/schema?expectedVersion=0", mapping.toString(), 200);
                var pool = server.getBean(HikariDataSource.class);
                var registry = server.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                try (var client = new org.ontograph.bolt.RawBoltClient(server.getBean(BoltServer.class).port())) {
                    client.run("MATCH (n:person {name:'marko'}) RETURN n.age");
                    awaitFaultRecovery(() -> !faultQueries(setup.getConnection(), marker).isEmpty(), 5000);
                    long before = proxy.acceptedConnections();
                    proxy.mode(FaultProxy.Mode.BLACKHOLE);
                    long started = System.nanoTime();
                    client.reset();
                    int responses = 0;
                    while (client.receive() != 0x70) assertTrue(++responses <= 3, "RESET 未恢复协议状态");
                    awaitFaultRecovery(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0
                            && registry.get("ontograph.query.inflight").gauge().value() == 0, 5000);
                    assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5000,
                            "取消通路同时不可用时，未在网络期限内释放查询与连接");
                    assertTrue(proxy.acceptedConnections() > before, "未尝试新建 JDBC 取消连接");
                    assertTrue(proxy.droppedBytes() > 0, "未实际丢弃网络数据");
                    assertTrue(errors.list.stream().anyMatch(event -> event.getFormattedMessage().contains("Doris 取消请求失败")),
                            "未保留取消失败诊断");
                    assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "cancelled").timer().count());
                    int managementPort = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                    management(managementPort, "/actuator/health/readiness", 503);
                    management(managementPort, "/actuator/health/liveness", 200);
                    proxy.mode(FaultProxy.Mode.PASS);
                    awaitFaultRecovery(() -> server.getBean(DorisHealthIndicator.class).health().getStatus()
                            .equals(org.springframework.boot.actuate.health.Status.UP), 10000);
                    management(managementPort, "/actuator/health/readiness", 200);
                    // COUNT 不读取慢表达式，验证同一 Bolt 连接 RESET 后可再次使用，且查询额度已归还。
                    client.run("MATCH (n:person) RETURN count(n) AS total");
                    assertEquals(0x70, client.receive());
                    client.pull();
                    assertEquals(0x71, client.receive());
                    assertEquals(0x70, client.receive());
                    assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                } finally {
                    proxy.mode(FaultProxy.Mode.PASS);
                    // 网络完全丢失时不承诺服务器已收到取消；仅清理本用例唯一视图标记对应的查询。
                    for (long id : faultQueries(setup.getConnection(), marker)) setup.execute("KILL QUERY " + id);
                    awaitFaultRecovery(() -> faultQueries(setup.getConnection(), marker).isEmpty(), 5000);
                }
            } finally {
                logger.detachAppender(errors);
                errors.stop();
            }
        });
    }

    private static List<Long> faultQueries(Connection monitor, String marker) throws Exception {
        var ids = new ArrayList<Long>();
        try (var statement = monitor.createStatement()) {
            statement.setQueryTimeout(2);
            try (var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                while (rows.next()) {
                    String sql = rows.getString("Info");
                    if (sql != null && sql.contains(marker) && sql.contains("p_age")) ids.add(rows.getLong("Id"));
                }
            }
        }
        return ids;
    }

    private ServletWebServerApplicationContext startThroughProxy(String url) {
        return start(url, "--spring.datasource.hikari.maximum-pool-size=1", "--spring.datasource.hikari.minimum-idle=0",
                "--spring.datasource.hikari.connection-timeout=500", "--spring.datasource.hikari.validation-timeout=250",
                "--spring.datasource.hikari.data-source-properties.connectTimeout=750",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=1000", "--graph.max-concurrent-queries=1");
    }

    private static void awaitFaultRecovery(FaultCondition condition, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.check()) {
            assertTrue(System.nanoTime() < deadline, "故障验收条件未在期限内满足");
            Thread.sleep(25);
        }
    }

    private interface FaultCondition {
        boolean check() throws Exception;
    }

    @Test
    void observability_managementPort_reportsQueriesAndReadinessRecoveryWithoutAffectingLiveness() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            try (var server = start(url)) {
                int managementPort = server.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
                assertNotEquals(server.getWebServer().getPort(), managementPort);
                assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/liveness", 200));
                assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/readiness", 200));
                management(managementPort, "/actuator/env", 404);
                management(managementPort, "/graphs/modern/schema", 404);
                var mainHealth = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + server.getWebServer().getPort() + "/actuator/health")).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, mainHealth.statusCode());
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                request(server, "POST", "modern/query", "{\"cypher\":\"MATCH (n:person) RETURN n.name\"}", 200);
                request(server, "POST", "modern/query", "{\"cypher\":\"CREATE (n)\"}", 400);
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    assertEquals(4, session.run("MATCH (n:person) RETURN n.name").list().size());
                    assertThrows(ClientException.class, () -> session.run("CREATE (n)").consume());
                }
                String scrape = management(managementPort, "/actuator/prometheus", 200);
                assertTrue(scrape.matches("(?s).*ontograph_query_duration_seconds_count\\{outcome=\"success\"} 2(?:\\.0)?.*"), scrape);
                assertTrue(scrape.matches("(?s).*ontograph_query_duration_seconds_count\\{outcome=\"invalid\"} 2(?:\\.0)?.*"), scrape);
                assertTrue(scrape.contains("ontograph_query_rows_total 8.0"));
                assertTrue(scrape.contains("hikaricp_connections_active"));
                assertTrue(scrape.contains("http_server_requests_seconds_count"));
                assertFalse(scrape.contains("CREATE (n)"));
                assertFalse(scrape.contains("jdbc:mysql"));
                // 业务池满时独立健康池仍能探测 Doris。真实依赖中断由代理断网用例验证。
                var pool = server.getBean(HikariDataSource.class);
                var held = new ArrayList<Connection>();
                try {
                    for (int i = 0; i < pool.getMaximumPoolSize(); i++) held.add(pool.getConnection());
                    assertEquals(pool.getMaximumPoolSize(), pool.getHikariPoolMXBean().getActiveConnections());
                    assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/readiness", 200));
                    assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/liveness", 200));
                } finally {
                    for (var connection : held) connection.close();
                }
                assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/readiness", 200));
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                server.getBean(BoltServer.class).stop();
                assertEquals("{\"status\":\"DOWN\"}", management(managementPort, "/actuator/health/readiness", 503));
                assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/liveness", 200));
                server.getBean(BoltServer.class).start();
                assertEquals("{\"status\":\"UP\"}", management(managementPort, "/actuator/health/readiness", 200));
            }
        });
    }

    private String management(int port, String path, int status) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(java.time.Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response.body();
    }

    @Test
    void query_graphObjects_preservesTypesIdentityDirectionAndPathThroughDorisAndDriver() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO knows VALUES ('loop','v1','v1',0.7),('parallel','v1','v2',0.6)");
            setup.execute("INSERT INTO people VALUES ('nullable','nullable',NULL)");
            setup.execute("INSERT INTO software VALUES ('v1','sameID','java')");
            setup.execute("CREATE VIEW people_graph AS SELECT *, CAST('2000-01-02' AS DATE) born, "
                    + "CAST('12345678901234567890.1234' AS DECIMAL(30,4)) amount FROM people");
            var mapping = (ObjectNode) json.readTree(GraphFixtures.read(Path.of("examples/modern/schema.json")));
            ((ObjectNode) mapping.at("/vertices/person")).put("table", "people_graph");
            ((ObjectNode) mapping.at("/vertices/person/properties")).put("born", "born").put("amount", "amount");
            ((ObjectNode) mapping.at("/vertices/software/properties")).put("age", "lang");
            String markoId;
            try (var server = start(url)) {
                assertFalse(request(server, "PUT", "modern/schema?expectedVersion=0", mapping.toString(), 200).has("graph"));
                request(server, "PUT", "other/schema?expectedVersion=0", mapping.toString(), 200);
                String body = json.writeValueAsString(Map.of("cypher",
                        "MATCH (n:person {name:'marko'}) RETURN n AS node,n.age AS age"));
                var http = request(server, "POST", "modern/query", body, 200);
                var node = http.at("/rows/0/0");
                assertEquals("vertex", node.get("type").asText());
                assertEquals("v1", node.get("id").asText());
                assertEquals(29, node.at("/properties/age").asInt());
                assertEquals("2000-01-02", node.at("/properties/born").asText());
                assertEquals(new java.math.BigDecimal("12345678901234567890.1234"),
                        node.at("/properties/amount").decimalValue());
                markoId = node.get("elementId").asText();
                assertNotEquals(markoId, request(server, "POST", "other/query", body, 200)
                        .at("/rows/0/0/elementId").asText());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    var value = session.run("MATCH (n:person {name:'marko'}) RETURN n").single().get("n").asNode();
                    assertEquals(markoId, value.elementId());
                    assertEquals(29, value.get("age").asInt());
                    assertEquals("2000-01-02", value.get("born").asString());
                    assertEquals("12345678901234567890.1234", value.get("amount").asString());
                    var all = session.run("MATCH (n) RETURN n ORDER BY n.name").list(row -> row.get("n").asNode());
                    assertEquals(8, all.size());
                    var sameId = all.stream().filter(n -> n.containsKey("name")
                            && (n.get("name").asString().equals("sameID") || n.get("name").asString().equals("marko"))).toList();
                    assertEquals(2, sameId.size());
                    assertNotEquals(sameId.get(0).elementId(), sameId.get(1).elementId());
                    assertEquals("java", all.stream().filter(n -> n.get("name").asString().equals("sameID"))
                            .findFirst().orElseThrow().get("age").asString());
                    assertFalse(all.stream().filter(n -> n.get("name").asString().equals("nullable"))
                            .findFirst().orElseThrow().containsKey("age"));
                    var rows = session.run("MATCH p=(a:person {name:'vadas'})<-[r:knows]-(b:person {name:'marko'}) "
                            + "RETURN a,r,b,p ORDER BY r.weight").list();
                    assertEquals(2, rows.size());
                    var edge = rows.get(0).get("r").asRelationship();
                    var path = rows.get(0).get("p").asPath();
                    assertEquals(markoId, edge.startNodeElementId());
                    assertEquals(rows.get(0).get("a").asNode().elementId(), edge.endNodeElementId());
                    assertEquals(edge.elementId(), path.relationships().iterator().next().elementId());
                    assertEquals(1, path.length());
                    assertEquals("vadas", path.start().get("name").asString());
                    assertEquals(markoId, path.end().elementId());
                    assertNotEquals(edge.elementId(), rows.get(1).get("r").asRelationship().elementId());
                    var loops = session.run("MATCH p=(a:person {name:'marko'})-[r:knows]-(b:person {name:'marko'}) RETURN p").list();
                    assertEquals(1, loops.size());
                    assertEquals(1, loops.get(0).get("p").asPath().length());
                    var cycles = session.run("MATCH p=(a:person {name:'marko'})-[:knows]->(b:person {name:'vadas'})"
                            + "<-[:knows]-(c:person {name:'marko'}) RETURN p").list();
                    assertEquals(2, cycles.size());
                    for (var row : cycles) {
                        var cycle = row.get("p").asPath();
                        assertEquals(2, cycle.length());
                        assertEquals(cycle.start().elementId(), cycle.end().elementId());
                    }
                    assertEquals(0, session.run("MATCH p=(n:person {name:'marko'}) RETURN p").single().get("p").asPath().length());
                    var counts = session.run("MATCH (:person {name:'marko'})-[r:knows]->(n:person) RETURN n,count(r) AS total")
                            .list();
                    assertEquals(3, counts.size());
                    assertEquals(2, counts.stream().filter(row -> row.get("n").asNode().get("name").asString().equals("vadas"))
                            .findFirst().orElseThrow().get("total").asInt());
                }
            }
            // 连接和服务重启后使用相同源数据，字符串身份仍保持不变。
            try (var server = start(url);
                 var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                 var session = driver.session(SessionConfig.forDatabase("modern"))) {
                assertEquals(markoId, session.run("MATCH (n:person {name:'marko'}) RETURN n").single().get("n").asNode().elementId());
            }
        });
    }

    @Test
    void servesOnlyPublishedMappingsAndKeepsVersionAcrossRestart() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            String mapping = GraphFixtures.read(Path.of("examples/modern/schema.json"));
            String query = json.writeValueAsString(Map.of(
                    "cypher", "MATCH (:person {name:$name})-[:knows]->(p:person) RETURN p.name AS friend ORDER BY p.name",
                    "parameters", Map.of("name", "marko")));
            try (var server = start(url)) {
                var pool = server.getBean(HikariDataSource.class);
                assertEquals("ontograph-doris", pool.getPoolName());
                assertEquals(8, pool.getMaximumPoolSize());
                assertEquals(1, pool.getMinimumIdle());
                assertEquals(3000, pool.getConnectionTimeout());
                assertEquals("GRAPH_NOT_FOUND", request(server, "POST", "modern/query", query, 404).get("code").asText());
                assertEquals("ROUTE_NOT_FOUND", request(server, "GET", "invalid.name/schema", "", 404).get("code").asText());
                assertEquals("METHOD_NOT_ALLOWED", request(server, "GET", "modern/query", "", 405).get("code").asText());
                assertEquals("INVALID_JSON", request(server, "PUT", "modern/schema?expectedVersion=0", "{", 400).get("code").asText());
                assertEquals("BODY_TOO_LARGE", request(server, "PUT", "modern/schema?expectedVersion=0", " ".repeat(1024 * 1024 + 1), 413)
                        .get("code").asText());
                assertEquals(1, request(server, "PUT", "modern/schema?expectedVersion=0", mapping, 200).get("version").asInt());
                assertEquals("INVALID_SCHEMA", request(server, "PUT", "modern/schema?expectedVersion=1",
                        mapping.replace("\"id\":\"person_id\"", "\"id\":null"), 400).get("code").asText());
                assertEquals("INVALID_JSON", request(server, "PUT", "modern/schema?expectedVersion=1",
                        mapping.replace("\"table\":\"people\"", "\"table\":123"), 400).get("code").asText());
                assertEquals("INVALID_SCHEMA", request(server, "PUT", "modern/schema?expectedVersion=1",
                        mapping.replace("full_name", "missing_column"), 400).get("code").asText());
                assertEquals("INVALID_SCHEMA", request(server, "PUT", "modern/schema?expectedVersion=1",
                        mapping.replace("source_id", "weight"), 400).get("code").asText());
                assertEquals("INVALID_QUERY", request(server, "POST", "modern/query",
                        "{\"cypher\":\"MATCH (p:person {name:$missing}) RETURN p.name\"}", 400).get("code").asText());
                assertEquals("INVALID_QUERY", request(server, "POST", "modern/query",
                        "{\"cypher\":\"MATCH (p:person {name:$name}) RETURN p.name\","
                                + "\"parameters\":{\"name\":{\"value\":\"marko\"}}}", 400).get("code").asText());
                assertEquals("INVALID_QUERY", request(server, "POST", "modern/query",
                        "{\"cypher\":\"CREATE (p:person)\"}", 400).get("code").asText());
                assertEquals(1, request(server, "GET", "modern/schema", "", 200).get("version").asInt());
                assertEquals(json.readTree("{\"version\":1,\"columns\":[\"friend\"],"
                                + "\"rows\":[[\"josh\"],[\"vadas\"]],\"truncated\":false}"),
                        request(server, "POST", "modern/query", query, 200));
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(),
                        AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("modern"))) {
                    driver.verifyConnectivity();
                    String cypher = "MATCH (:person {name:$name})-[:knows]->(p:person) RETURN p.name AS friend ORDER BY p.name";
                    var friends = session.run(cypher, Map.of("name", "marko")).list(row -> row.get("friend").asString());
                    assertEquals(List.of("josh", "vadas"), friends);
                    assertThrows(ClientException.class, () -> session.run("CREATE (p:person)").consume());
                    assertEquals(4L, session.run("MATCH (p:person) RETURN count(p) AS total")
                            .single().get("total").asLong());
                }
                assertEquals(2, request(server, "PUT", "modern/schema?expectedVersion=1", mapping, 200).get("version").asInt());
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            }
            try (var restarted = start(url)) {
                assertEquals(2, request(restarted, "GET", "modern/schema", "", 200).get("version").asInt());
                assertEquals(2, request(restarted, "POST", "modern/query", query, 200).get("version").asInt());
            }
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LDBC_V1_DIR", matches = ".+")
    void query_ldbcSmallDataset_matchesExpectedThroughApi() throws Exception {
        Path fixture = Path.of(System.getenv("LDBC_V1_DIR"));
        withDatabase((url, setup) -> {
            loadLdbc(fixture.resolve("postgres/test-data"), setup);
            // 该小数据集不足默认100000行，显式降低配置以继续验证截断，而非依赖旧默认值。
            try (var server = start(url, "--graph.query.max-result-rows=500")) {
                request(server, "PUT", "snb/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/ldbc/schema.json")), 200);
                var cases = json.readTree(Files.readString(Path.of("docs/testing/ldbc-snb-v1-expected.json"))).get("cases");
                int verified = 0;
                for (var test : cases) {
                    String operation = test.get("operation").asText();
                    String family = operation.startsWith("IS") ? "short" : "complex";
                    String cypher = Files.readString(fixture.resolve("cypher/queries/interactive-" + family + "-"
                            + operation.substring(2) + ".cypher"));
                    String body = json.writeValueAsString(Map.of("cypher", cypher.substring(cypher.indexOf("MATCH")),
                            "parameters", test.get("parameters")));
                    var actual = request(server, "POST", "snb/query", body, 200);
                    assertEquals(1, actual.get("version").asInt());
                    assertFalse(actual.get("truncated").asBoolean());
                    assertEquals(test.get("columns"), actual.get("columns"), operation);
                    var expected = json.readTree(test.get("rows").toString().replace("+0000", "Z"));
                    assertEquals(expected, actual.get("rows"), operation);
                    verified++;
                }
                assertEquals(7, verified);
                var count = request(server, "POST", "snb/query",
                        "{\"cypher\":\"MATCH (n) RETURN count(n)\"}", 200);
                assertEquals(222 + 8142 + csv(fixture.resolve("postgres/test-data/static/place_0_0.csv"))
                                .stream().filter(row -> row[3].equals("city")).count(),
                        count.get("rows").get(0).get(0).asLong());
                var page = request(server, "POST", "snb/query",
                        "{\"cypher\":\"MATCH (m:Message) RETURN m.id ORDER BY m.id\"}", 200);
                assertEquals(500, page.get("rows").size());
                assertTrue(page.get("truncated").asBoolean());
                var bounded = request(server, "POST", "snb/query",
                        "{\"cypher\":\"MATCH (m:Message) RETURN m.id ORDER BY m.id LIMIT 2\"}", 200);
                assertEquals(2, bounded.get("rows").size());
                assertFalse(bounded.get("truncated").asBoolean());
            }
        });
    }

    @Test
    void query_shortestPath_resolvesDeepSameMissingAndAmbiguousEndpoints() throws Exception {
        withDatabase((url, setup) -> {
            for (String command : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!command.isBlank()) setup.execute(command);
            setup.execute("INSERT INTO people VALUES ('v7','tail',31),('v8','josh',32)");
            setup.execute("INSERT INTO knows VALUES ('e13','v4','v6',1),('e14','v7','v6',1),"
                    + "('e15','v6','v6',1),('e16','v2','missing',1),('e17','missing','v7',1)");
            String cypher = "MATCH (a:person {name:$start}), (b:person {name:$finish}), "
                    + "path = shortestPath((a)-[:knows*]-(b)) "
                    + "RETURN CASE path IS NULL WHEN true THEN -1 ELSE length(path) END AS distance";
            try (var server = start(url)) {
                request(server, "PUT", "modern/schema?expectedVersion=0", GraphFixtures.read(Path.of("examples/modern/schema.json")), 200);
                for (var expected : Map.of("tail", "[[4]]", "vadas", "[[0]]", "absent", "[]").entrySet()) {
                    String body = json.writeValueAsString(Map.of("cypher", cypher,
                            "parameters", Map.of("start", "vadas", "finish", expected.getKey())));
                    assertEquals(json.readTree(expected.getValue()),
                            request(server, "POST", "modern/query", body, 200).get("rows"));
                }
                String ambiguous = json.writeValueAsString(Map.of("cypher", cypher,
                        "parameters", Map.of("start", "vadas", "finish", "josh")));
                assertEquals("INVALID_QUERY", request(server, "POST", "modern/query", ambiguous, 400)
                        .get("code").asText());
                String lengthQuery = "MATCH (a:person {name:$start}), (b:person {name:$finish}), "
                        + "p=shortestPath((a)%s(b)) RETURN length(p) AS distance";
                for (var test : List.of(
                        List.of("marko", "peter", "-[:knows*]->", "[[2]]"),
                        List.of("peter", "marko", "<-[:knows*]-", "[[2]]"),
                        List.of("peter", "marko", "-[:knows*]->", "[]"),
                        List.of("vadas", "tail", "-[:knows*..3]-", "[]"),
                        List.of("vadas", "tail", "-[:knows*..4]-", "[[4]]"),
                        List.of("vadas", "vadas", "-[:knows*..0]-", "[[0]]"),
                        List.of("marko", "vadas", "-[:knows*..0]-", "[]"),
                        List.of("marko", "absent", "-[:knows*]-", "[]"))) {
                    String body = json.writeValueAsString(Map.of("cypher", lengthQuery.formatted(test.get(2)),
                            "parameters", Map.of("start", test.get(0), "finish", test.get(1))));
                    assertEquals(json.readTree(test.get(3)),
                            request(server, "POST", "modern/query", body, 200).get("rows"), test.toString());
                }
            }
        });
    }

    private static void loadLdbc(Path data, Statement setup) throws Exception {
        String buckets = " BUCKETS 1 PROPERTIES ('replication_num'='1')";
        setup.execute("CREATE TABLE snb_person (id BIGINT, first_name VARCHAR(128), last_name VARCHAR(128),"
                + " gender VARCHAR(20), birthday DATE, created DATETIME(3), ip VARCHAR(64), browser VARCHAR(64), city BIGINT)"
                + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + buckets);
        setup.execute("CREATE TABLE snb_city (id BIGINT) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + buckets);
        setup.execute("CREATE TABLE snb_post (id BIGINT, creator BIGINT)"
                + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + buckets);
        setup.execute("CREATE TABLE snb_comment (id BIGINT, creator BIGINT, parent BIGINT,"
                + " created DATETIME(3), content STRING)"
                + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + buckets);
        setup.execute("CREATE TABLE snb_knows (id BIGINT, src BIGINT, dst BIGINT, created DATETIME(3))"
                + " DUPLICATE KEY(id) DISTRIBUTED BY HASH(id)" + buckets);
        setup.execute("CREATE VIEW snb_message AS SELECT id,creator FROM snb_post UNION ALL SELECT id,creator FROM snb_comment");
        var people = csv(data.resolve("dynamic/person_0_0.csv"));
        var cities = csv(data.resolve("static/place_0_0.csv")).stream().filter(row -> row[3].equals("city")).toList();
        var posts = csv(data.resolve("dynamic/post_0_0.csv"));
        var comments = csv(data.resolve("dynamic/comment_0_0.csv"));
        var knows = csv(data.resolve("dynamic/person_knows_person_0_0.csv"));
        assertEquals(825, knows.size());
        assertEquals(222, people.size());
        assertEquals(5924, posts.size());
        assertEquals(2218, comments.size());
        var db = setup.getConnection();
        insert(db, "snb_person", people.stream().map(row -> new String[]{row[0], row[1], row[2], row[3],
                row[4], dorisDateTime(row[5]), row[6], row[7], row[8]}).toList());
        insert(db, "snb_city", cities.stream().map(row -> new String[]{row[0]}).toList());
        insert(db, "snb_post", posts.stream().map(row -> new String[]{row[0], row[8]}).toList());
        insert(db, "snb_comment", comments.stream().map(row -> new String[]{row[0], row[6],
                row[8].isEmpty() ? row[9] : row[8], dorisDateTime(row[1]), row[4]}).toList());
        var friendships = new ArrayList<String[]>();
        for (int i = 0; i < knows.size(); i++) {
            var row = knows.get(i);
            friendships.add(new String[]{Integer.toString(i + 1), row[0], row[1], dorisDateTime(row[2])});
        }
        insert(db, "snb_knows", friendships);
    }

    private static String dorisDateTime(String value) {
        return value.substring(0, 23).replace('T', ' ');
    }

    private static List<String[]> csv(Path path) throws Exception {
        // 这些上游文件使用竖线分隔，测试只选取 验收查询需要的列。
        try (var lines = Files.lines(path)) {
            return lines.skip(1).map(line -> line.split("\\|", -1)).toList();
        }
    }

    private static void insert(Connection db, String table, List<String[]> rows) throws SQLException {
        for (int offset = 0; offset < rows.size(); offset += 500) {
            var batch = rows.subList(offset, Math.min(offset + 500, rows.size()));
            String tuple = "(" + String.join(",", Collections.nCopies(batch.get(0).length, "?")) + ")";
            try (var insert = db.prepareStatement("INSERT INTO " + table + " VALUES "
                    + String.join(",", Collections.nCopies(batch.size(), tuple)))) {
                int index = 1;
                for (String[] row : batch)
                    for (String value : row) insert.setString(index++, value);
                insert.executeUpdate();
            }
        }
    }

    private ServletWebServerApplicationContext start(String url, String... additional) {
        var options = new ArrayList<>(List.of(
                "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.port=0", "--graph.state-dir=" + state, "--graph.jdbc-url=" + url,
                "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        options.addAll(Arrays.asList(additional));
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, options.toArray(String[]::new));
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/graphs/" + route))
                .header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofSeconds(15))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        // 与异构遍历共用可选现场采集，保留15秒期限及原始响应，不重发失败请求。
        var result = DorisRequestDiagnostics.send(server, client, request);
        assertEquals(status, result.statusCode(), result.body());
        return json.readTree(result.body());
    }

    public interface DatabaseTest {
        void run(String url, Statement statement) throws Exception;
    }

    public static void withDatabase(DatabaseTest test) throws Exception {
        String base = System.getenv("DORIS_TEST_URL");
        try (var database = DorisTestDatabase.create(base, "graph_api");
             var db = DriverManager.getConnection(base, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var setup = db.createStatement()) {
            String name = database.name();
            setup.execute("USE " + name);
            int options = base.indexOf('?');
            String address = options < 0 ? base : base.substring(0, options);
            String url = address.substring(0, address.lastIndexOf('/') + 1) + name
                    + (options < 0 ? "" : base.substring(options));
            try (var fixture = GraphFixtures.use(name)) {
                test.run(url, setup);
            }
        }
    }
}
