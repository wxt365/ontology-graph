package org.ontograph.executor.frontier;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.bolt.BoltServer;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 异构键与路径语义使用独立带类型 DFS 对照，不依赖产品执行器构造期望值。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class HeterogeneousTraversalTest {
    private static final String A = "9223372036854775808", B = "9223372036854775809", E = "9223372036854775810";
    private static final String TYPES = "K|B|BV|O|T|A|L|S";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;

    private record Vertex(String label, String id) {
    }

    private record Edge(String label, String id, Vertex source, Vertex target, Double weight) {
        String key() {
            return label + ":" + id;
        }
    }

    private record Trail(List<Vertex> vertices, List<String> edges) {
    }

    @Test
    void query_heterogeneousExpansion_matchesTypedOracleAndPreservesDirectionAndFilters() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url)) {
                publish(server);
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    String relation = direction.equals("IN") ? "<-[r:" + TYPES + "*0..3]-"
                            : "-[r:" + TYPES + "*0..3]" + (direction.equals("OUT") ? "->" : "-");
                    String query = "MATCH p=(a:Person {name:'a'})" + relation + "(b:Software) RETURN p,r,length(p),b";
                    var actual = query(server, query).get("rows");
                    var expected = new ArrayList<Trail>();
                    enumerate(new Vertex("Person", A), "Software", direction, 3, edges,
                            new ArrayList<>(List.of(new Vertex("Person", A))), new ArrayList<>(), expected);
                    assertFalse(expected.isEmpty(), direction);
                    assertEquals(expected.size(), actual.size(), direction);
                    var signatures = new HashSet<Trail>();
                    var byKey = new HashMap<String, Edge>();
                    edges.forEach(edge -> byKey.put(edge.key(), edge));
                    for (var row : actual) {
                        var vertices = new ArrayList<Vertex>();
                        var pathEdges = new ArrayList<String>();
                        var identities = new HashMap<Vertex, String>();
                        row.at("/0/vertices").forEach(vertex -> {
                            var labels = vertex.get("labels");
                            var key = new Vertex(labels.get(labels.size() - 1).asText(), vertex.get("id").asText());
                            vertices.add(key);
                            identities.put(key, vertex.get("elementId").asText());
                        });
                        assertEquals(new Vertex("Person", A), vertices.getFirst());
                        for (int i = 0; i < row.at("/0/edges").size(); i++) {
                            var edge = row.at("/0/edges").get(i);
                            String key = edge.get("label").asText() + ":" + edge.get("id").asText();
                            pathEdges.add(key);
                            var original = byKey.get(key);
                            assertNotNull(original);
                            assertEquals(identities.get(original.source), edge.get("source").asText());
                            assertEquals(identities.get(original.target), edge.get("target").asText());
                            assertEquals(edge.get("elementId"), row.get(1).get(i).get("elementId"));
                        }
                        assertEquals(pathEdges.size(), new HashSet<>(pathEdges).size());
                        assertEquals(pathEdges.size(), row.get(2).asInt());
                        assertEquals(row.at("/0/vertices").get(vertices.size() - 1).get("elementId"), row.get(3).get("elementId"));
                        signatures.add(new Trail(vertices, pathEdges));
                    }
                    assertEquals(new HashSet<>(expected), signatures, direction);
                }
                String weighted = "MATCH p=(a:Person {name:'a'})-[r:" + TYPES + "*0..3 {weight:1}]-(b:Software) RETURN p,r";
                var eligible = edges.stream().filter(edge -> edge.weight != null && edge.weight == 1).toList();
                var expected = new ArrayList<Trail>();
                enumerate(new Vertex("Person", A), "Software", "BOTH", 3, eligible,
                        new ArrayList<>(List.of(new Vertex("Person", A))), new ArrayList<>(), expected);
                assertEquals(expected.size(), query(server, weighted).get("rows").size());
                assertEquals("[[0]]", query(server, "MATCH p=(a:Person {name:'a'})-[r:B*0]->(b:Software) RETURN count(p)").get("rows").toString());
                var vacuous = query(server, "MATCH p=(a:Person {name:'a'})-[r:K|O*0..3 {weight:1,note:'x'}]->(b:Person) RETURN length(p),r");
                assertEquals("[[0,[]]]", vacuous.get("rows").toString(), "零跳不能因所有边类型均不满足属性而被丢弃");
                assertEquals("[[\"b1\"]]", query(server, "MATCH (a:Person {name:'a'})-[:" + TYPES
                        + "*0..3]-(b:Software) RETURN DISTINCT b.name AS name ORDER BY name SKIP 1 LIMIT 1").get("rows").toString());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var result = session.run("MATCH p=(a:Person {name:'a'})-[r:B*1]->(b:Software) RETURN p,r").single();
                    var path = result.get("p").asPath();
                    assertEquals(1, path.length());
                    String identity = result.get("r").asList(value -> value.asRelationship()).getFirst().elementId();
                    String rawId = new String(Base64.getUrlDecoder().decode(identity.substring(identity.lastIndexOf(':') + 1)),
                            java.nio.charset.StandardCharsets.UTF_8);
                    assertEquals(E, rawId);
                    assertNotEquals(path.start().elementId(), path.end().elementId(), "同值 ID 的异类顶点不能合并");
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_fixedTypeChoices_preservesNativeKeysCountsAndZeroPrefixThroughRestAndBolt() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            try (var server = start(url)) {
                publish(server);
                String pattern = "MATCH p=(a:Person {name:'a'})-[r:K*0]->(b:Person)-[e:B|BV|:B]->(c:Software) ";
                var rows = query(server, pattern + "RETURN p,r,e,count(DISTINCT e),length(p)").get("rows");
                assertEquals(2, rows.size());
                var types = new HashSet<String>();
                for (var row : rows) {
                    types.add(row.at("/2/label").asText());
                    assertEquals(E, row.at("/2/id").asText());
                    assertEquals(0, row.get(1).size());
                    assertEquals(1, row.get(3).asInt());
                    assertEquals(1, row.get(4).asInt());
                }
                assertEquals(Set.of("B", "BV"), types);
                assertEquals("[[2,2,2,1]]", query(server, pattern + "RETURN count(p),count(DISTINCT p),count(DISTINCT e),count(DISTINCT r)").get("rows").toString());
                assertEquals("[[0,0]]", query(server, pattern.replace("name:'a'", "name:'missing'") + "RETURN count(p),count(DISTINCT e)").get("rows").toString());
                String direct = "MATCH p=(a:Person {name:'a'})-[e:B|BV]->(b:Software) RETURN p,e";
                assertEquals(2, query(server, direct).get("rows").size(), "短固定链的 SQL 路径也须支持类型选择");
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var records = session.run(pattern + "RETURN p,e,r").list();
                    assertEquals(2, records.size());
                    for (var record : records) {
                        assertEquals(1, record.get("p").asPath().length());
                        assertTrue(Set.of("B", "BV").contains(record.get("e").asRelationship().type()));
                        assertTrue(record.get("r").asList().isEmpty());
                    }
                }
            }
        });
    }

    @Test
    void query_unlabeledFrontier_matchesTypedOracleCountsAndEmptyEdgeDomain() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            // 全类型三方向语义使用默认批次；既有异构用例继续以批次 2 验证分批精度。
            try (var server = start(url, "--graph.traversal.batch-size=128")) {
                publish(server);
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    String relation = direction.equals("IN") ? "<-[r*0..3]-"
                            : "-[r*0..3]" + (direction.equals("OUT") ? "->" : "-");
                    String pattern = "MATCH p=(a {name:'a'})" + relation + "(b) ";
                    var expected = new ArrayList<Trail>();
                    var a = new Vertex("Person", A);
                    enumerate(a, null, direction, 3, edges, new ArrayList<>(List.of(a)), new ArrayList<>(), expected);
                    var actual = query(server, pattern + "RETURN p,r,length(p),b").get("rows");
                    assertEquals(expected.size(), actual.size(), direction);
                    var signatures = new HashSet<Trail>();
                    var byKey = new HashMap<String, Edge>();
                    edges.forEach(edge -> byKey.put(edge.key(), edge));
                    for (var row : actual) {
                        var vertices = new ArrayList<Vertex>();
                        var pathEdges = new ArrayList<String>();
                        var identities = new HashMap<Vertex, String>();
                        row.at("/0/vertices").forEach(vertex -> {
                            var labels = vertex.get("labels");
                            var key = new Vertex(labels.get(labels.size() - 1).asText(), vertex.get("id").asText());
                            vertices.add(key);
                            identities.put(key, vertex.get("elementId").asText());
                        });
                        for (int i = 0; i < row.at("/0/edges").size(); i++) {
                            var edge = row.at("/0/edges").get(i);
                            String key = edge.get("label").asText() + ":" + edge.get("id").asText();
                            pathEdges.add(key);
                            var original = byKey.get(key);
                            assertNotNull(original);
                            assertEquals(identities.get(original.source), edge.get("source").asText());
                            assertEquals(identities.get(original.target), edge.get("target").asText());
                            assertEquals(edge.get("elementId"), row.get(1).get(i).get("elementId"));
                        }
                        assertEquals(pathEdges.size(), row.get(2).asInt());
                        assertEquals(row.at("/0/vertices").get(vertices.size() - 1).get("elementId"), row.get(3).get("elementId"));
                        signatures.add(new Trail(vertices, pathEdges));
                    }
                    assertEquals(new HashSet<>(expected), signatures, direction);
                    var counts = query(server, pattern + "RETURN count(p),count(DISTINCT p),count(DISTINCT a),count(DISTINCT b),count(DISTINCT r)").get("rows").get(0);
                    assertEquals(expected.size(), counts.get(0).asInt());
                    assertEquals(expected.size(), counts.get(1).asInt());
                    assertEquals(1, counts.get(2).asInt());
                    assertEquals(expected.stream().map(trail -> trail.vertices.getLast()).distinct().count(), counts.get(3).asLong());
                    assertEquals(expected.stream().map(Trail::edges).distinct().count(), counts.get(4).asLong());
                }
                // 五个身份主标签顶点；SoftwareChild 不得导致 b1 被额外枚举一次。
                assertEquals("[[5,5,5,5,1]]", query(server,
                        "MATCH p=(a)-[r*0]-(b) RETURN count(p),count(DISTINCT p),count(DISTINCT a),count(DISTINCT b),count(DISTINCT r)").get("rows").toString());
                var shortTrails = new ArrayList<Trail>();
                var root = new Vertex("Person", A);
                enumerate(root, null, "OUT", 2, edges, new ArrayList<>(List.of(root)), new ArrayList<>(), shortTrails);
                long splitMatches = shortTrails.stream().mapToLong(trail -> trail.edges.size() == 1 ? 2 : 1).sum();
                assertEquals("[[" + splitMatches + "," + shortTrails.size() + "]]", query(server,
                        "MATCH p=(a {name:'a'})-[r*0..1]->(b)-[s*0..1]->(c) RETURN count(p),count(DISTINCT p)").get("rows").toString());
                String suffix = "MATCH p=(a {name:'a'})-[r*0]->(b)-[e]->(c {name:'b'}) ";
                var suffixRows = query(server, suffix + "RETURN p,e,r,b,c").get("rows");
                assertEquals(2, suffixRows.size());
                var labels = new HashSet<String>();
                for (var row : suffixRows) {
                    labels.add(row.at("/1/label").asText());
                    assertEquals(E, row.at("/1/id").asText());
                    assertTrue(row.get(2).isEmpty());
                    assertEquals(A, row.at("/3/id").asText());
                    assertEquals(A, row.at("/4/id").asText());
                    assertNotEquals(row.at("/3/elementId"), row.at("/4/elementId"));
                }
                assertEquals(Set.of("B", "BV"), labels);
                assertEquals("[[2,2,1,1,2,1]]", query(server, suffix
                        + "RETURN count(p),count(DISTINCT p),count(DISTINCT b),count(DISTINCT c),count(DISTINCT e),count(DISTINCT r)").get("rows").toString());
                var expectedChild = new ArrayList<Trail>();
                var a = new Vertex("Person", A);
                enumerate(a, "Software", "BOTH", 3, edges, new ArrayList<>(List.of(a)), new ArrayList<>(), expectedChild);
                long childCount = expectedChild.stream().filter(trail -> trail.vertices.getLast().id.equals("b1")).count();
                var children = query(server, "MATCH p=(a {name:'a'})-[r*0..3]-(b:SoftwareChild) RETURN b").get("rows");
                assertEquals(childCount, children.size());
                children.forEach(row -> assertEquals("b1", row.at("/0/id").asText()));
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var records = session.run(suffix + "RETURN p,e,r").list();
                    assertEquals(2, records.size());
                    for (var record : records) {
                        var path = record.get("p").asPath();
                        assertEquals(1, path.length());
                        assertNotEquals(path.start().elementId(), path.end().elementId());
                        assertTrue(Set.of("B", "BV").contains(record.get("e").asRelationship().type()));
                        assertTrue(record.get("r").asList().isEmpty());
                    }
                }
                var original = schema();
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(original.vertices(), Map.of(), original.identityLabels())));
                assertEquals("[[5,5,5,1]]", query(server,
                        "MATCH p=(a)-[r*0..2]-(b) RETURN count(p),count(DISTINCT a),count(DISTINCT b),count(DISTINCT r)").get("rows").toString());
                assertEquals("[[0,0,0]]", query(server,
                        "MATCH p=(a)-[r*1..2]-(b) RETURN count(p),count(DISTINCT b),count(DISTINCT r)").get("rows").toString());
                assertEquals("[[0,0]]", query(server,
                        "MATCH p=(a)-[*0]->(b)-[e]->(c) RETURN count(p),count(DISTINCT e)").get("rows").toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_unlabeledSeedLimit_isGlobalAndReleasesConnection() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            try (var server = start(url, "--graph.traversal.max-seeds=1")) {
                publish(server);
                request(server, "POST", "query", json.writeValueAsString(Map.of("cypher", "MATCH (a)-[*0]->(b) RETURN count(*)")), 422);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                assertEquals("[[2]]", query(server, "MATCH (a:Person) RETURN count(*)").get("rows").toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_fixedMultiPatterns_joinsSharedVariablesAndRespectsMatchScopes() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url)) {
                publish(server);
                String pattern = "MATCH p=(a:Person {name:'a'})-[r:K]->(b:Person), q=(b)-[s:B|BV]->(c:Software) ";
                var rows = query(server, pattern + "RETURN p,q,b,r,s,length(p),length(q)").get("rows");
                assertEquals(3, rows.size());
                for (var row : rows) {
                    assertEquals(row.at("/0/vertices/1/elementId"), row.at("/1/vertices/0/elementId"));
                    assertEquals(row.at("/2/elementId"), row.at("/1/vertices/0/elementId"));
                    assertEquals(row.at("/3/elementId"), row.at("/0/edges/0/elementId"));
                    assertEquals(row.at("/4/elementId"), row.at("/1/edges/0/elementId"));
                    assertEquals(1, row.get(5).asInt());
                    assertEquals(1, row.get(6).asInt());
                }
                assertEquals("[[3,2,3,2]]", query(server, pattern
                        + "RETURN count(p),count(DISTINCT p),count(DISTINCT q),count(DISTINCT b)").get("rows").toString());
                assertEquals("[[\"a1\"]]", query(server, pattern + "RETURN DISTINCT b.name AS name ORDER BY name SKIP 1 LIMIT 1").get("rows").toString());
                String repeated = "MATCH (a:Person {name:'a'})-[r:K]->(b:Person), (a)-[s:K]->(b) RETURN count(*)";
                assertEquals("[[0]]", query(server, repeated).get("rows").toString());
                assertEquals("[[2]]", query(server, repeated.replace(", (a)", " MATCH (a)")).get("rows").toString());
                assertEquals("[[2,2]]", query(server,
                        "MATCH (a:Person {name:'a'})-[r:K]->(b) WHERE a.name='a' "
                                + "MATCH (a)-[r:K]->(b) WHERE b.name<>a.name OR b.name='a' RETURN count(r),count(DISTINCT r)").get("rows").toString());
                assertEquals("[[4,2,2]]", query(server,
                        "MATCH p=(a:Person {name:'a'})-[:K]->(b), q=(c:Software) RETURN count(p),count(DISTINCT p),count(DISTINCT q)").get("rows").toString());
                var cycles = query(server, "MATCH p=(a:Person {name:'a'})-[:K]->(b)-[:K]->(a) RETURN p,length(p)").get("rows");
                assertEquals(1, cycles.size());
                assertEquals(2, cycles.get(0).get(1).asInt());
                assertEquals(cycles.at("/0/0/vertices/0/elementId"), cycles.at("/0/0/vertices/2/elementId"));
                assertEquals("[[0]]", query(server, "MATCH (a:Person {name:'a'}), (a:Software) RETURN count(*)").get("rows").toString());
                assertEquals("[[1]]", query(server, "MATCH (a)-[e:S]->(b) RETURN count(e)").get("rows").toString());
                assertEquals("[[1]]", query(server, "MATCH (a:Software)-[e:S]->(b:Person) RETURN count(e)").get("rows").toString());
                assertEquals("[[1]]", query(server, "MATCH (a:Software), (a:SoftwareChild) RETURN count(DISTINCT a)").get("rows").toString());
                assertEquals("[[\"child\",\"b1\"]]", query(server,
                        "MATCH (a:Software), (a:SoftwareChild) WHERE a.childOnly='child' RETURN a.childOnly,a.name").get("rows").toString());
                assertEquals("[[1]]", query(server,
                        "MATCH (a:Software)-[:L*0]->(b), (a:SoftwareChild) WHERE a.childOnly='child' RETURN count(*)").get("rows").toString());
                var labeled = query(server, "MATCH p=(a:Software)-[:L*0]->(b), q=(a:SoftwareChild) RETURN p,q").get("rows");
                assertEquals(1, labeled.size());
                assertEquals("SoftwareChild", labeled.at("/0/1/vertices/0/labels/0").asText());
                assertEquals(labeled.at("/0/0/vertices/0/elementId"), labeled.at("/0/1/vertices/0/elementId"));
                assertEquals("[[0]]", query(server, "MATCH p=(a:Person {name:'missing'}), (b:Software) RETURN count(DISTINCT p)").get("rows").toString());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var records = session.run(pattern + "RETURN p,q,r,s").list();
                    assertEquals(3, records.size());
                    for (var record : records) {
                        var p = record.get("p").asPath();
                        var q = record.get("q").asPath();
                        assertEquals(p.end().elementId(), q.start().elementId());
                        assertEquals(record.get("r").asRelationship().elementId(), p.relationships().iterator().next().elementId());
                        assertEquals(record.get("s").asRelationship().elementId(), q.relationships().iterator().next().elementId());
                    }
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_variableMultiPatterns_matchesJoinedTypedOracleAndReusesBoundSeeds() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            // 唯一的初始种子为 a；第二个模式从共享 b 继续，不能另行扫描全图种子。
            try (var server = start(url, "--graph.traversal.batch-size=128", "--graph.traversal.max-seeds=1")) {
                publish(server);
                var root = new Vertex("Person", A);
                var first = new ArrayList<Trail>();
                enumerate(root, null, "BOTH", 2, edges, new ArrayList<>(List.of(root)), new ArrayList<>(), first);
                String base = "MATCH p=(a {name:'a'})-[r*0..2]-(b), q=(b)-[s*0..1]->(c) ";
                for (boolean separate : List.of(false, true)) {
                    var expected = new HashSet<List<Trail>>();
                    for (var p : first) {
                        var second = new ArrayList<Trail>();
                        var b = p.vertices.getLast();
                        enumerate(b, null, "OUT", 1, edges, new ArrayList<>(List.of(b)), new ArrayList<>(), second);
                        for (var q : second)
                            if (separate || Collections.disjoint(p.edges, q.edges)) expected.add(List.of(p, q));
                    }
                    String pattern = separate ? base.replace(", q=", " MATCH q=") : base;
                    var rows = query(server, pattern + "RETURN p,q,r,s,b,c,length(p),length(q)").get("rows");
                    assertEquals(expected.size(), rows.size(), "separate=" + separate);
                    var actual = new HashSet<List<Trail>>();
                    for (var row : rows) {
                        var p = trail(row.get(0));
                        var q = trail(row.get(1));
                        actual.add(List.of(p, q));
                        assertEquals(p.vertices.getLast(), q.vertices.getFirst());
                        assertEquals(p.edges.size(), row.get(2).size());
                        assertEquals(q.edges.size(), row.get(3).size());
                        assertEquals(p.edges.size(), row.get(6).asInt());
                        assertEquals(q.edges.size(), row.get(7).asInt());
                        assertEquals(row.at("/0/vertices").get(p.vertices.size() - 1).get("elementId"), row.at("/4/elementId"));
                        assertEquals(row.at("/1/vertices").get(q.vertices.size() - 1).get("elementId"), row.at("/5/elementId"));
                    }
                    assertEquals(expected, actual);
                    var counts = query(server, pattern + "RETURN count(p),count(DISTINCT p),count(DISTINCT q),count(DISTINCT b),count(DISTINCT s)").get("rows").get(0);
                    assertEquals(expected.size(), counts.get(0).asInt());
                    assertEquals(expected.stream().map(pair -> pair.get(0)).distinct().count(), counts.get(1).asLong());
                    assertEquals(expected.stream().map(pair -> pair.get(1)).distinct().count(), counts.get(2).asLong());
                    assertEquals(expected.stream().map(pair -> pair.get(0).vertices.getLast()).distinct().count(), counts.get(3).asLong());
                    assertEquals(expected.stream().map(pair -> pair.get(1).edges).distinct().count(), counts.get(4).asLong());
                }
                String lists = "MATCH p=(a:Person {name:'a'})-[r:K*0..2]->(b) MATCH q=(a)-[r:K*0..2]->(b) ";
                assertEquals("[[5,5,5]]", query(server, lists + "RETURN count(p),count(DISTINCT p),count(DISTINCT q)").get("rows").toString());
                assertEquals("[[1]]", query(server, lists.replace(" MATCH q=", ", q=") + "RETURN count(p)").get("rows").toString());
                assertEquals("[[0,0]]", query(server, lists.replace("name:'a'", "name:'missing'") + "RETURN count(p),count(DISTINCT q)").get("rows").toString());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var records = session.run(lists + "RETURN p,q,r").list();
                    assertEquals(5, records.size());
                    for (var record : records) {
                        var p = record.get("p").asPath();
                        var q = record.get("q").asPath();
                        assertEquals(p.length(), q.length());
                        assertEquals(p.length(), record.get("r").asList().size());
                        assertEquals(p.start().elementId(), q.start().elementId());
                        assertEquals(p.end().elementId(), q.end().elementId());
                    }
                }
                var fixed = query(server, "MATCH (a:Person {name:'a'})-[:K*0]->(t), p=(a)-[r:K]->(b) MATCH q=(a)-[r:K]->(b) RETURN p,q,r").get("rows");
                assertEquals(2, fixed.size());
                for (var row : fixed) assertEquals(row.at("/0/edges/0/elementId"), row.at("/1/edges/0/elementId"));
                var limit = request(server, "POST", "query", json.writeValueAsString(Map.of("cypher",
                        "MATCH (a:Person {name:'a'})-[*0]->(b), (c:Software) RETURN count(*)")), 422);
                assertEquals("TRAVERSAL_LIMIT", limit.get("code").asText());
                assertEquals("[[2]]", query(server, "MATCH (a:Person) RETURN count(*)").get("rows").toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_listQuantifiers_preserveEmptyListsAndPathLengthFiltering() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            try (var server = start(url, "--graph.traversal.batch-size=128")) {
                publish(server);
                String base = "MATCH p=(a:Person {name:'a'})-[r:K*0..2]->(b) WHERE ";
                for (var entry : Map.of("ALL", 5, "ANY", 4, "NONE", 1, "SINGLE", 2).entrySet())
                    assertEquals("[[" + entry.getValue() + "]]", query(server, base + entry.getKey() + "(e IN r WHERE e.weight>0) RETURN count(p)").get("rows").toString(), entry.getKey());
                assertEquals("[[2]]", query(server, base + "length(p)>1 RETURN count(p)").get("rows").toString());
                assertEquals("[[2]]", query(server, "MATCH p=(a:Person {name:'a'})-[:K]->(b) WHERE length(p)=1 RETURN count(p)").get("rows").toString());
            }
        });
    }

    @Test
    void query_listQuantifiers_matchThreeValuedTypedOracle() throws Exception {
        withDatabase((url, setup) -> {
            var original = populate(setup);
            setup.execute("UPDATE k SET weight=NULL WHERE id='back'");
            var edges = original.stream().map(edge -> edge.label.equals("K") && edge.id.equals("back")
                    ? new Edge(edge.label, edge.id, edge.source, edge.target, null) : edge).toList();
            var byKey = new HashMap<String, Edge>();
            edges.forEach(edge -> byKey.put(edge.key(), edge));
            var root = new Vertex("Person", A);
            var paths = new ArrayList<Trail>();
            enumerate(root, null, "BOTH", 2, edges, new ArrayList<>(List.of(root)), new ArrayList<>(), paths);
            try (var server = start(url, "--graph.traversal.batch-size=128")) {
                publish(server);
                String base = "MATCH p=(a:Person {name:'a'})-[r:" + TYPES + "*0..2]-(b) WHERE ";
                for (String quantifier : List.of("ALL", "ANY", "NONE", "SINGLE"))
                    for (boolean negate : List.of(false, true)) {
                        var expected = new HashSet<Trail>();
                        for (var path : paths) {
                            var truths = path.edges.stream().map(key -> {
                                var weight = byKey.get(key).weight;
                                return weight == null ? null : weight >= 1;
                            }).toList();
                            Boolean truth = listTruth(quantifier, truths);
                            if (Boolean.valueOf(!negate).equals(truth)) expected.add(path);
                        }
                        String predicate = quantifier + "(e IN r WHERE e.weight>=1)";
                        var rows = query(server, base + (negate ? "NOT " : "") + predicate + " RETURN p").get("rows");
                        var actual = new HashSet<Trail>();
                        rows.forEach(row -> actual.add(trail(row.get(0))));
                        assertEquals(expected.size(), rows.size(), predicate + ", negate=" + negate);
                        assertEquals(expected, actual, predicate + ", negate=" + negate);
                    }
                assertEquals("[[" + paths.size() + "]]", query(server, base + "ALL(e IN r WHERE e.unmapped IS NULL) RETURN count(p)").get("rows").toString());
                assertEquals("[[1]]", query(server, base + "NONE(e IN r WHERE e.unmapped>0) RETURN count(p)").get("rows").toString());
                for (var entry : Map.of("ALL", 1, "ANY", 0, "NONE", 1, "SINGLE", 0).entrySet())
                    assertEquals("[[" + entry.getValue() + "]]", query(server, base + entry.getKey() + "(e IN r WHERE NULL) RETURN count(p)").get("rows").toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_pathLists_preserveRepeatedVerticesCorrelationAndMultiplePatterns() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            var root = new Vertex("Person", A);
            var paths = new ArrayList<Trail>();
            var eligible = edges.stream().filter(edge -> !edge.label.equals("S")).toList();
            enumerate(root, null, "BOTH", 2, eligible, new ArrayList<>(List.of(root)), new ArrayList<>(), paths);
            var expected = new HashSet<Trail>();
            for (var path : paths) if (path.vertices.stream().filter(root::equals).count() == 1) expected.add(path);
            try (var server = start(url, "--graph.traversal.batch-size=128")) {
                publish(server);
                String base = "MATCH p=(a:Person {name:'a'})-[r:K|B|BV|O|T|A|L*0..2]-(b) WHERE ";
                String predicate = "SINGLE(x IN nodes(p) WHERE x.name=a.name)";
                var rows = query(server, base + predicate + " RETURN p").get("rows");
                var actual = new HashSet<Trail>();
                rows.forEach(row -> actual.add(trail(row.get(0))));
                assertEquals(expected, actual);
                assertEquals(expected.size(), rows.size());
                assertEquals("[[" + expected.size() + "]]", query(server, base
                        + "SINGLE(a IN nodes(p) WHERE a.name='a') AND a.name='a' RETURN count(p)").get("rows").toString());
                assertEquals("[[4,2,2]]", query(server, "MATCH p=(a:Person {name:'a'})-[r:K*0..1]->(b)-[e:B|BV]->(c) "
                        + "WHERE ALL(x IN relationships(p) WHERE x.weight>=1) RETURN count(p),count(DISTINCT r),count(DISTINCT e)").get("rows").toString());
                assertEquals("[[3]]", query(server, "MATCH p=(a:Person {name:'a'})-[r:K*0..1]->(b)-[e:B|BV]->(c) "
                        + "WHERE ANY(x IN r WHERE x.weight>=e.weight) RETURN count(p)").get("rows").toString());
                String multiple = "MATCH p=(a:Person {name:'a'})-[r:K*0..1]->(b), q=(b)-[s:B|BV*1]->(c) "
                        + "WHERE ALL(x IN relationships(q) WHERE x.weight>=1) AND ANY(x IN r WHERE x.weight>=1) ";
                assertEquals("[[2,2]]", query(server, multiple + "RETURN count(p),count(DISTINCT q)").get("rows").toString());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var records = session.run(multiple + "RETURN p,q,r,s").list();
                    assertEquals(2, records.size());
                    for (var record : records) {
                        var p = record.get("p").asPath();
                        var q = record.get("q").asPath();
                        assertEquals(p.end().elementId(), q.start().elementId());
                        assertEquals(1, p.length());
                        assertEquals(1, q.length());
                        assertEquals(1, record.get("r").asList().size());
                        assertEquals(1, record.get("s").asList().size());
                    }
                }
                var original = schema();
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(original.vertices(), Map.of(), original.identityLabels())));
                assertEquals("[[5]]", query(server, "MATCH p=(a) WHERE ALL(e IN relationships(p) WHERE e.missing>0) RETURN count(p)").get("rows").toString());
                assertEquals("[[0]]", query(server, "MATCH p=(a) WHERE ANY(e IN relationships(p) WHERE e.missing>0) RETURN count(p)").get("rows").toString());
                assertEquals("[[0]]", query(server, "MATCH p=(a {name:'missing'}) WHERE ALL(x IN nodes(p) WHERE true) RETURN count(p)").get("rows").toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    /**
     * 测试侧只对独立 DFS 的成员序列求值，不复用产品的 SQL 或候选列表。
     */
    private static Boolean listTruth(String quantifier, List<Boolean> values) {
        int yes = Collections.frequency(values, true), no = Collections.frequency(values, false);
        boolean unknown = values.contains(null);
        return switch (quantifier) {
            case "ALL" -> no > 0 ? Boolean.FALSE : unknown ? null : Boolean.TRUE;
            case "ANY" -> yes > 0 ? Boolean.TRUE : unknown ? null : Boolean.FALSE;
            case "NONE" -> yes > 0 ? Boolean.FALSE : unknown ? null : Boolean.TRUE;
            case "SINGLE" -> yes > 1 ? Boolean.FALSE : unknown ? null : Boolean.valueOf(yes == 1);
            default -> throw new AssertionError(quantifier);
        };
    }

    @Test
    void query_shortestObjects_preserveTypedIdentityAndReturnProjectionLists() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url, "--graph.shortest.batch-size=512")) {
                publish(server);
                String base = "MATCH (a:Person {name:'a'}), (b:Software {name:'b'}), p=shortestPath((a)-[:B|BV*]->(b)) ";
                var result = query(server, base + "RETURN p,length(p) AS hops,nodes(p) AS ns,relationships(p) AS rs,a,b,a.name,b.name");
                var row = result.get("rows").get(0);
                assertEquals(1, result.get("rows").size());
                assertEquals(1, row.get(1).asInt());
                assertEquals(A, row.at("/0/vertices/0/id").asText());
                assertEquals(A, row.at("/0/vertices/1/id").asText());
                assertNotEquals(row.at("/0/vertices/0/elementId"), row.at("/0/vertices/1/elementId"));
                assertEquals(row.get(2), row.at("/0/vertices"));
                assertEquals(row.get(3), row.at("/0/edges"));
                assertEquals(row.get(4), row.at("/0/vertices/0"));
                assertEquals(row.get(5), row.at("/0/vertices/1"));
                assertEquals("a", row.get(6).asText());
                assertEquals("b", row.get(7).asText());
                assertEquals(E, row.at("/0/edges/0/id").asText());
                record Scenario(String fromLabel, String fromName, Vertex from, String toLabel, String toName,
                                Vertex to,
                                String types, String direction, int maximum, Double weight) {
                }
                var person = new Vertex("Person", A);
                var person1 = new Vertex("Person", B);
                var software = new Vertex("Software", A);
                var software1 = new Vertex("Software", "b1");
                var tag = new Vertex("Tag", "1");
                var scenarios = List.of(
                        new Scenario("Person", "a", person, "Software", "b", software, "B|BV", "OUT", 3, null),
                        new Scenario("Software", "b", software, "Person", "a", person, "B|BV", "IN", 3, null),
                        new Scenario("Person", "a", person, "Tag", "tag", tag, "B|L|T", "OUT", 3, null),
                        new Scenario("Software", "b", software, "Person", "a1", person1, "O", "OUT", 3, null),
                        new Scenario("Software", "b1", software1, "Person", "a", person, "S", "OUT", 3, null),
                        new Scenario("Software", "b", software, "Person", "a", person, "S", "OUT", 3, null),
                        new Scenario("Person", "a", person, "SoftwareChild", "child", software1, "B|L", "OUT", 3, null),
                        new Scenario("Software", "b", software, "Person", "a", person, "B|BV", "OUT", 3, null),
                        new Scenario("Person", "a", person, "Tag", "tag", tag, "B|L|T", "OUT", 2, null),
                        new Scenario("Person", "a", person, "Tag", "tag", tag, "", "BOTH", 1, null),
                        new Scenario("Tag", "tag", tag, "Person", "a", person, "", "OUT", 1, null),
                        new Scenario("Software", "b1", software1, "SoftwareChild", "child", software1, "B|K", "OUT", 0, 7d),
                        new Scenario("Person", "a", person, "Software", "b", software, "B", "OUT", 0, null),
                        new Scenario("Person", "a", person, "Software", "b1", software1, "B|K", "OUT", 3, 1d));
                var byKey = new HashMap<String, Edge>();
                edges.forEach(edge -> byKey.put(edge.key(), edge));
                for (var scenario : scenarios) {
                    var types = scenario.types.isEmpty() ? null : Set.of(scenario.types.split("\\|"));
                    var selected = edges.stream().filter(edge -> (types == null || types.contains(edge.label))
                            && (scenario.weight == null || Objects.equals(edge.weight, scenario.weight))).toList();
                    var possible = new ArrayList<Trail>();
                    enumerate(scenario.from, scenario.to.label, scenario.direction, scenario.maximum, selected,
                            new ArrayList<>(List.of(scenario.from)), new ArrayList<>(), possible);
                    possible.removeIf(path -> !path.vertices.getLast().equals(scenario.to));
                    int minimum = possible.stream().mapToInt(path -> path.edges.size()).min().orElse(-1);
                    String relation = (scenario.direction.equals("IN") ? "<-[" : "-[") + (scenario.types.isEmpty() ? "" : ":" + scenario.types)
                            + "*.." + scenario.maximum + (scenario.weight == null ? "" : " {weight:" + scenario.weight + "}") + "]" + (scenario.direction.equals("OUT") ? "->" : "-");
                    String query = "MATCH (a:" + scenario.fromLabel + " {name:'" + scenario.fromName + "'}), (b:" + scenario.toLabel + " {name:'" + scenario.toName + "'}), "
                            + "p=shortestPath((a)" + relation + "(b)) RETURN p,length(p),nodes(p),relationships(p),a,b,a.name,b.name";
                    var rows = query(server, query).get("rows");
                    if (minimum < 0) {
                        assertTrue(rows.isEmpty(), scenario.toString());
                        continue;
                    }
                    assertEquals(1, rows.size(), scenario.toString());
                    var actual = rows.get(0);
                    var path = trail(actual.get(0));
                    assertEquals(minimum, path.edges.size(), scenario.toString());
                    assertTrue(possible.contains(path), scenario.toString());
                    assertEquals(minimum, actual.get(1).asInt());
                    assertEquals(actual.get(2), actual.at("/0/vertices"));
                    assertEquals(actual.get(3), actual.at("/0/edges"));
                    assertEquals(scenario.fromName, actual.get(6).asText());
                    assertEquals(scenario.toName, actual.get(7).asText());
                    var identities = new HashMap<Vertex, String>();
                    for (int index = 0; index < path.vertices.size(); index++)
                        identities.put(path.vertices.get(index), actual.at("/0/vertices").get(index).get("elementId").asText());
                    for (var relationship : actual.at("/0/edges")) {
                        var original = byKey.get(relationship.get("label").asText() + ":" + relationship.get("id").asText());
                        assertNotNull(original);
                        assertEquals(identities.get(original.source), relationship.get("source").asText());
                        assertEquals(identities.get(original.target), relationship.get("target").asText());
                    }
                }
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("typed"))) {
                    var record = session.run(base + "RETURN p,nodes(p) AS ns,relationships(p) AS rs,a,b,length(p) AS hops").single();
                    var path = record.get("p").asPath();
                    assertEquals(1, path.length());
                    assertEquals(1, record.get("hops").asInt());
                    assertEquals(path.start().elementId(), record.get("a").asNode().elementId());
                    assertEquals(path.end().elementId(), record.get("b").asNode().elementId());
                    assertEquals(2, record.get("ns").asList(value -> value.asNode()).size());
                    assertEquals(1, record.get("rs").asList(value -> value.asRelationship()).size());
                    var reversed = session.run("MATCH (a:Software {name:'b'}), (b:Person {name:'a'}), p=shortestPath((a)<-[:B|BV*]-(b)) RETURN p,relationships(p) AS rs").single();
                    var reversePath = reversed.get("p").asPath();
                    var reverseEdge = reversed.get("rs").asList(value -> value.asRelationship()).getFirst();
                    assertEquals(reversePath.end().elementId(), reverseEdge.startNodeElementId());
                    assertEquals(reversePath.start().elementId(), reverseEdge.endNodeElementId());
                }
                // 两个 Person 前驱同时指向新终点，最小源 ID 对应的边是 za；不能错误拼成 MIN(edge_id)=aa。
                String end = "9223372036854775820";
                setup.execute("INSERT INTO p VALUES (" + end + ",'dest')");
                setup.execute("INSERT INTO k VALUES ('za'," + A + "," + end + ",1,'x'),('aa'," + B + "," + end + ",1,'x')");
                var correlated = query(server, "MATCH (a:Software {name:'b'}), (b:Person {name:'dest'}), p=shortestPath((a)-[:K|B|O*]-(b)) RETURN p,length(p)").get("rows").get(0);
                assertEquals(2, correlated.get(1).asInt());
                assertEquals("za", correlated.at("/0/edges/1/id").asText());
                assertEquals(A, correlated.at("/0/vertices/1/id").asText());
                var original = schema();
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(original.vertices(), Map.of(), original.identityLabels())));
                var unreachable = query(server, base.replace(":B|BV*", "*") + "RETURN p,length(p),nodes(p),relationships(p),CASE p IS NULL WHEN true THEN -1 ELSE length(p) END,a.name,b.name").get("rows");
                assertEquals("[[null,null,null,null,-1,\"a\",\"b\"]]", unreachable.toString());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_adaptiveDistance_matchesTypedOracleWithSingleKeyBatches() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url, "--graph.shortest.batch-size=1")) {
                publish(server);
                record Endpoint(String label, String name, Vertex vertex) { }
                var endpoints = List.of(
                        new Endpoint("Person", "a", new Vertex("Person", A)),
                        new Endpoint("Tag", "tag", new Vertex("Tag", "1")),
                        new Endpoint("SoftwareChild", "child", new Vertex("Software", "b1")));
                for (var source : endpoints) for (var target : endpoints) {
                    var paths = new ArrayList<Trail>();
                    enumerate(source.vertex, target.vertex.label, "BOTH", 3, edges,
                            new ArrayList<>(List.of(source.vertex)), new ArrayList<>(), paths);
                    int expected = paths.stream().filter(path -> path.vertices.getLast().equals(target.vertex))
                            .mapToInt(path -> path.edges.size()).min().orElse(-1);
                    String text = "MATCH (a:" + source.label + " {name:'" + source.name + "'}),"
                            + "(b:" + target.label + " {name:'" + target.name + "'}),"
                            + "p=shortestPath((a)-[*..3]-(b)) "
                            + "RETURN CASE p IS NULL WHEN true THEN -1 ELSE length(p) END";
                    assertEquals(expected, query(server, text).at("/rows/0/0").asInt(), text);
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_shortestBudgets_failWithoutPartialPathsAndRecover() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            for (String setting : List.of("--graph.shortest.max-visited=1", "--graph.shortest.max-neighbors=1")) {
                try (var server = start(url, setting)) {
                    publish(server);
                    String query = "MATCH (a:Person {name:'a'}), (b:Person {name:'a1'}), p=shortestPath((a)-[:K*]->(b)) RETURN p";
                    var failed = request(server, "POST", "query", json.writeValueAsString(Map.of("cypher", query)), 422);
                    assertEquals("TRAVERSAL_LIMIT", failed.get("code").asText());
                    assertFalse(failed.has("rows"));
                    assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                    assertEquals("[[2]]", query(server, "MATCH (a:Person) RETURN count(*)").get("rows").toString());
                }
            }
        });
    }

    private Trail trail(JsonNode path) {
        var vertices = new ArrayList<Vertex>();
        var edges = new ArrayList<String>();
        path.get("vertices").forEach(vertex -> {
            var labels = vertex.get("labels");
            vertices.add(new Vertex(labels.get(labels.size() - 1).asText(), vertex.get("id").asText()));
        });
        path.get("edges").forEach(edge -> edges.add(edge.get("label").asText() + ":" + edge.get("id").asText()));
        return new Trail(vertices, edges);
    }

    private List<Edge> populate(Statement setup) throws Exception {
        String suffix = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
        setup.execute("CREATE TABLE p (id LARGEINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + suffix);
        setup.execute("CREATE TABLE s (id VARCHAR(32) NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + suffix);
        setup.execute("CREATE TABLE child LIKE s");
        setup.execute("CREATE TABLE t (id BIGINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + suffix);
        setup.execute("INSERT INTO p VALUES (" + A + ",'a'),(" + B + ",'a1')");
        setup.execute("INSERT INTO s VALUES ('" + A + "','b'),('b1','b1')");
        setup.execute("INSERT INTO child VALUES ('b1','child')");
        setup.execute("INSERT INTO t VALUES (1,'tag')");
        String[][] definitions = {{"k", "VARCHAR(32)", "LARGEINT", "LARGEINT"}, {"b", "LARGEINT", "LARGEINT", "VARCHAR(32)"},
                {"bv", "VARCHAR(32)", "LARGEINT", "VARCHAR(32)"}, {"o", "VARCHAR(32)", "VARCHAR(32)", "LARGEINT"},
                {"tagged", "VARCHAR(32)", "VARCHAR(32)", "BIGINT"}, {"assigned", "VARCHAR(32)", "BIGINT", "LARGEINT"},
                {"linked", "VARCHAR(32)", "VARCHAR(32)", "VARCHAR(32)"}, {"special", "VARCHAR(32)", "VARCHAR(32)", "LARGEINT"}};
        for (var definition : definitions)
            setup.execute("CREATE TABLE " + definition[0] + " (id " + definition[1] + " NOT NULL,src " + definition[2]
                    + ",dst " + definition[3] + ",weight DOUBLE,note VARCHAR(16)) UNIQUE KEY(id)" + suffix);
        setup.execute("INSERT INTO k VALUES ('shared'," + A + "," + B + ",1,'x'),('back'," + B + "," + A + ",2,'x'),('loop'," + A + "," + A + ",1,'x')");
        setup.execute("INSERT INTO b VALUES (" + E + "," + A + ",'" + A + "',1,'x'),(9223372036854775811," + B + ",'b1',0.5,'x'),(9223372036854775812," + A + ",'missing',1,'x')");
        setup.execute("INSERT INTO bv VALUES ('" + E + "'," + A + ",'" + A + "',1,'x')");
        setup.execute("INSERT INTO o VALUES ('shared','" + A + "'," + B + ",1,'x')");
        setup.execute("INSERT INTO tagged VALUES ('tag','b1',1,1,'x')");
        setup.execute("INSERT INTO assigned VALUES ('assign',1," + A + ",1,'x')");
        setup.execute("INSERT INTO linked VALUES ('shared','" + A + "','b1',1,'x'),('loop','" + A + "','" + A + "',1,'x')");
        // child 中没有 A：该边源端悬空，不能因 child 与 Software 共享身份标签而错误接受。
        setup.execute("INSERT INTO special VALUES ('invalid','" + A + "'," + A + ",1,'x'),('valid','b1'," + A + ",1,'x')");
        var a = new Vertex("Person", A);
        var a1 = new Vertex("Person", B);
        var b = new Vertex("Software", A);
        var b1 = new Vertex("Software", "b1");
        var tag = new Vertex("Tag", "1");
        return List.of(new Edge("K", "shared", a, a1, 1d), new Edge("K", "back", a1, a, 2d), new Edge("K", "loop", a, a, 1d),
                new Edge("B", E, a, b, 1d), new Edge("B", "9223372036854775811", a1, b1, 0.5d), new Edge("BV", E, a, b, 1d),
                new Edge("O", "shared", b, a1, null), new Edge("T", "tag", b1, tag, 1d), new Edge("A", "assign", tag, a, 1d),
                new Edge("L", "shared", b, b1, 1d), new Edge("L", "loop", b, b, 1d), new Edge("S", "valid", b1, a, 1d));
    }

    private Schema schema() {
        var vertices = Map.of("Person", GraphFixtures.mapping("p", "id", null, null, null, null, Map.of("name", "name")),
                "Software", GraphFixtures.mapping("s", "id", null, null, null, null, Map.of("name", "name")),
                "SoftwareChild", GraphFixtures.mapping("child", "id", null, null, null, null, Map.of("name", "name", "childOnly", "name")),
                "Tag", GraphFixtures.mapping("t", "id", null, null, null, null, Map.of("name", "name")));
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        edges.put("K", edge("k", "Person", "Person", true));
        edges.put("B", edge("b", "Person", "Software", true));
        edges.put("BV", edge("bv", "Person", "Software", true));
        edges.put("O", edge("o", "Software", "Person", false));
        edges.put("T", edge("tagged", "Software", "Tag", true));
        edges.put("A", edge("assigned", "Tag", "Person", true));
        edges.put("L", edge("linked", "Software", "Software", true));
        edges.put("S", edge("special", "SoftwareChild", "Person", true));
        return new Schema(vertices, edges, Map.of("SoftwareChild", "Software"));
    }

    private Schema.Mapping edge(String table, String from, String to, boolean weight) {
        return GraphFixtures.mapping(table, "id", from, to, "src", "dst", weight ? Map.of("weight", "weight") : Map.of("note", "note"));
    }

    private static void enumerate(Vertex current, String endpoint, String direction, int max, List<Edge> edges,
                                  List<Vertex> vertices, List<String> used, List<Trail> result) {
        if (endpoint == null || current.label.equals(endpoint))
            result.add(new Trail(List.copyOf(vertices), List.copyOf(used)));
        if (used.size() == max) return;
        for (var edge : edges) {
            if (used.contains(edge.key())) continue;
            Vertex next = !direction.equals("IN") && edge.source.equals(current) ? edge.target
                    : !direction.equals("OUT") && edge.target.equals(current) ? edge.source : null;
            if (next == null) continue;
            vertices.add(next);
            used.add(edge.key());
            enumerate(next, endpoint, direction, max, edges, vertices, used, result);
            used.removeLast();
            vertices.removeLast();
        }
    }

    private ServletWebServerApplicationContext start(String url, String... overrides) {
        var args = new ArrayList<>(List.of(
                "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.port=0", "--graph.state-dir=" + state,
                "--graph.jdbc-url=" + url, "--graph.traversal.batch-size=2", "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        for (String override : overrides) {
            String key = override.substring(0, override.indexOf('=') + 1);
            args.removeIf(arg -> arg.startsWith(key));
            args.add(override);
        }
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, args.toArray(String[]::new));
    }

    private void publish(ServletWebServerApplicationContext server) throws Exception {
        request(server, "PUT", "schema", json.writeValueAsString(schema()));
    }

    private JsonNode query(ServletWebServerApplicationContext server, String cypher) throws Exception {
        return request(server, "POST", "query", json.writeValueAsString(Map.of("cypher", cypher)));
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body) throws Exception {
        return request(server, method, route, body, 200);
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/graphs/typed/" + route))
                .header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(15))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var result = org.ontograph.DorisRequestDiagnostics.send(server, client, request);
        assertEquals(status, result.statusCode(), result.body());
        return json.readTree(result.body());
    }
}
