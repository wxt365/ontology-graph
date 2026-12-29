package org.ontograph.executor.frontier;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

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
import org.ontograph.metadata.Schema;
import org.ontograph.planner.CompositeKeyTest;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.GraphServerTest.withDatabase;

/**
 * 随机测试库中的原生复合键；验证 SQL、Frontier、BFS 及 REST/Bolt 共用身份。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class CompositeKeyDorisTest {
    private static final String A = "9223372036854775808", B = "9223372036854775809", C = "9223372036854775810";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir
    Path state;

    private record Vertex(String site, String id) {
    }

    private record Edge(String site, String id, Vertex source, Vertex target) {
    }

    private record Trail(List<Vertex> vertices, List<String> edges) {
    }

    private List<Edge> populate(Statement setup) throws Exception {
        String suffix = " DISTRIBUTED BY HASH(site,local_id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
        setup.execute("CREATE TABLE people (site VARCHAR(32) NOT NULL,local_id LARGEINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(site,local_id)" + suffix);
        setup.execute("CREATE TABLE relations (site VARCHAR(32) NOT NULL,local_id LARGEINT NOT NULL,source_site VARCHAR(32),source_id LARGEINT,target_site VARCHAR(32),target_id LARGEINT,weight INT) UNIQUE KEY(site,local_id)" + suffix);
        setup.execute("INSERT INTO people VALUES ('图:;' ," + A + ",'a'),('other'," + A + ",'b'),(''," + B + ",'c'),('other'," + C + ",'d')");
        setup.execute("CREATE VIEW members AS SELECT * FROM people WHERE name='b'");
        var a = new Vertex("图:;", A);
        var b = new Vertex("other", A);
        var c = new Vertex("", B);
        var d = new Vertex("other", C);
        var edges = List.of(new Edge("p", A, a, b), new Edge("q", A, a, b), new Edge("r", B, b, c),
                new Edge("loop", B, b, b), new Edge("back", B, c, a), new Edge("last", C, c, d), new Edge("alt", C, b, d));
        var rows = new ArrayList<String>();
        for (var e : edges)
            rows.add("('" + e.site + "'," + e.id + ",'" + e.source.site + "'," + e.source.id + ",'" + e.target.site + "'," + e.target.id + ",1)");
        setup.execute("INSERT INTO relations VALUES " + String.join(",", rows));
        return edges;
    }

    private Schema schema() {
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        vertices.put("Person", CompositeKeyTest.vertex("people"));
        vertices.put("Child", CompositeKeyTest.vertex("members"));
        return new Schema(vertices, Map.of("R", CompositeKeyTest.edge("relations", "Person", "Person")), Map.of("Child", "Person"));
    }

    @Test
    void query_fixedAndEnumeratedPaths_matchIndependentOracleAcrossDirectionsAndProtocols() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                assertEquals("[[4]]", query(server, "MATCH (a:Person) RETURN count(DISTINCT a)").toString());
                var direct = query(server, "MATCH p=(a:Person {name:'a'})-[r:R]->(b:Person {name:'b'}) RETURN p,r,a,b");
                assertEquals(2, direct.size(), "同号平行边不能被合并");
                String identity = direct.at("/0/2/elementId").asText();
                assertNotEquals(identity, direct.at("/0/3/elementId").asText(), "local_id 相同不表示同一顶点");
                for (String direction : List.of("OUT", "IN", "BOTH")) {
                    String relation = direction.equals("IN") ? "<-[r:R*0..3]-" : "-[r:R*0..3]" + (direction.equals("OUT") ? "->" : "-");
                    String pattern = "MATCH p=(a:Person {name:'a'})" + relation + "(b:Person) ";
                    var expected = new HashSet<Trail>();
                    enumerate(new Vertex("图:;", A), direction, edges, new ArrayList<>(List.of(new Vertex("图:;", A))), new ArrayList<>(), expected);
                    var rows = query(server, pattern + "RETURN p,r,length(p)");
                    var actual = new HashSet<Trail>();
                    for (var row : rows) {
                        actual.add(trail(row.get(0)));
                        assertEquals(row.at("/0/edges"), row.get(1));
                        assertEquals(row.get(1).size(), row.get(2).asInt());
                        assertEquals(identity, row.at("/0/vertices/0/elementId").asText());
                        checkEdgeEndpoints(row.get(0), edges);
                    }
                    assertEquals(expected, actual, direction);
                    assertEquals(expected.size(), rows.size(), direction);
                    assertEquals(expected.size(), query(server, pattern + "RETURN count(DISTINCT p)").at("/0/0").asInt());
                }
                assertEquals("[[2]]", query(server, "MATCH (a:Person {name:'a'})-[:R*0]->(x:Person)-[e:R]->(b:Person {name:'b'}) RETURN count(DISTINCT e)").toString());
                assertEquals("[[2]]", query(server, "MATCH p=(a:Person {name:'a'})-[r:R*1]->(b:Person) WHERE ALL(e IN r WHERE e.weight=1) RETURN count(p)").toString());
                assertEquals("[[2]]", query(server, "MATCH (a:Person {name:'a'})-[r:R*1]->(b:Person) MATCH (a)-[r:R*1]->(b) RETURN count(*)").toString());
                assertEquals("[[0]]", query(server, "MATCH p=(a:Person {name:'missing'})-[:R*1..2]->(b) RETURN count(p)").toString());
                assertEquals("[[1]]", query(server, "MATCH (a:Person),(b:Child) WHERE a.name=b.name RETURN count(*)").toString());
                var childEdges = Map.of("S", CompositeKeyTest.edge("relations", "Child", "Person"));
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(schema().vertices(), childEdges, schema().identityLabels())), 200);
                assertEquals("[[3]]", query(server, "MATCH (a:Person)-[:S]->(b) RETURN count(*)").toString(), "子标签成员必须按完整键筛选");
                assertEquals("[[3]]", query(server, "MATCH (a:Person)-[:S*1]->(b) RETURN count(*)").toString());
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("composite"))) {
                    var records = session.run("MATCH p=(a:Person {name:'a'})-[r:R*1]->(b:Person {name:'b'}) RETURN p,r,a").list();
                    assertEquals(2, records.size());
                    for (var record : records) {
                        assertEquals(identity, record.get("a").asNode().elementId());
                        assertEquals(identity, record.get("p").asPath().start().elementId());
                        assertEquals(identity, record.get("r").asList(v -> v.asRelationship()).getFirst().startNodeElementId());
                    }
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void shortest_compositePredecessorsAndMultipleProperties_returnsActualShortestTrail() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                String pattern = "MATCH (a:Person {site:'图:;',localId:" + A + "}), (b:Person {site:'other',localId:" + C + "}), p=shortestPath((a)-[:R*]->(b)) ";
                var path = query(server, pattern + "RETURN p,length(p),nodes(p),relationships(p),a,b").get(0);
                assertEquals(2, path.get(1).asInt());
                assertEquals(path.at("/0/vertices"), path.get(2));
                assertEquals(path.at("/0/edges"), path.get(3));
                var possible = new HashSet<Trail>();
                enumerate(new Vertex("图:;", A), "OUT", edges, new ArrayList<>(List.of(new Vertex("图:;", A))), new ArrayList<>(), possible);
                assertTrue(possible.contains(trail(path.get(0))));
                checkEdgeEndpoints(path.get(0), edges);
                // 从 c 出发，a 和 b 同时成为前驱，目标 d 的聚合必须选择同一行的完整源键与边键。
                var correlated = query(server, pattern.replace("site:'图:;',localId:" + A, "site:'',localId:" + B).replace("-[:R*]->", "-[:R*]-") + "RETURN p,length(p)").get(0);
                assertEquals(1, correlated.get(1).asInt());
                checkEdgeEndpoints(correlated.get(0), edges);
                assertEquals(2, query(server, "MATCH (a:Person {name:'a'}), (b:Person {name:'b'}), p=shortestPath((a)-[:R*]->(b)) RETURN nodes(p)").at("/0/0").size());
                try (var driver = GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none());
                     var session = driver.session(SessionConfig.forDatabase("composite"))) {
                    assertEquals(2, session.run(pattern + "RETURN p").single().get("p").asPath().length());
                }
                // 第一层两条边指向不同前驱，第二层边键与源键排序交叉，不能分别 MIN 各分量。
                setup.execute("CREATE VIEW no_last AS SELECT * FROM relations WHERE site<>'last'");
                var added = List.of(new Edge("az", A, new Vertex("图:;", A), new Vertex("", B)),
                        new Edge("za", A, new Vertex("", B), new Vertex("other", C)));
                setup.execute("INSERT INTO relations VALUES ('az'," + A + ",'图:;'," + A + ",''," + B + ",1),('za'," + A + ",''," + B + ",'other'," + C + ",1)");
                var all = new ArrayList<>(edges);
                all.addAll(added);
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(schema().vertices(),
                        Map.of("R", CompositeKeyTest.edge("no_last", "Person", "Person")), schema().identityLabels())), 200);
                var tied = query(server, pattern + "RETURN p,length(p)").get(0);
                assertEquals(2, tied.get(1).asInt());
                checkEdgeEndpoints(tied.get(0), all);
            }
        });
    }

    @Test
    void shortest_adaptiveDistance_preservesCompositeIdentityAcrossBothSides() throws Exception {
        withDatabase((url, setup) -> {
            var edges = populate(setup);
            var vertices = Map.of("a", new Vertex("图:;", A), "b", new Vertex("other", A),
                    "c", new Vertex("", B), "d", new Vertex("other", C));
            try (var server = start(url, 1)) {
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                for (var source : vertices.entrySet()) for (var target : vertices.entrySet()) {
                    var paths = new HashSet<Trail>();
                    enumerate(source.getValue(), "BOTH", edges,
                            new ArrayList<>(List.of(source.getValue())), new ArrayList<>(), paths);
                    int expected = paths.stream().filter(path -> path.vertices.getLast().equals(target.getValue()))
                            .mapToInt(path -> path.edges.size()).min().orElse(-1);
                    String text = "MATCH (a:Person {name:'" + source.getKey() + "'}),"
                            + "(b:Person {name:'" + target.getKey() + "'}),p=shortestPath((a)-[:R*]-(b)) "
                            + "RETURN CASE p IS NULL WHEN true THEN -1 ELSE length(p) END";
                    assertEquals(expected, query(server, text).at("/0/0").asInt(), text);
                }
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_mixedKeyAritiesAndDecimals_preservesNativeTypesAcrossUnlabeledSeedsAndLists() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            String suffix = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE tags (id BIGINT NOT NULL,name VARCHAR(32)) UNIQUE KEY(id)" + suffix);
            setup.execute("INSERT INTO tags VALUES (1,'tag')");
            setup.execute("CREATE TABLE docs (site VARCHAR(32) NOT NULL,local_id LARGEINT NOT NULL,fraction DECIMAL(20,3) NOT NULL,name VARCHAR(32)) UNIQUE KEY(site,local_id,fraction) DISTRIBUTED BY HASH(site) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            setup.execute("INSERT INTO docs VALUES ('文档:;'," + A + ",1.230,'doc')");
            setup.execute("CREATE TABLE pt (id VARCHAR(32) NOT NULL,source_site VARCHAR(32),source_id LARGEINT,target_id BIGINT) UNIQUE KEY(id)" + suffix);
            setup.execute("INSERT INTO pt VALUES ('pt','图:;'," + A + ",1)");
            setup.execute("CREATE TABLE td (site VARCHAR(32) NOT NULL,local_id LARGEINT NOT NULL,source_id BIGINT,target_site VARCHAR(32),target_id LARGEINT,target_fraction DECIMAL(20,3)) UNIQUE KEY(site,local_id) DISTRIBUTED BY HASH(site) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            setup.execute("INSERT INTO td VALUES ('td'," + A + ",1,'文档:;'," + A + ",1.230)");
            var vertices = new LinkedHashMap<String, Schema.Mapping>();
            vertices.put("Person", CompositeKeyTest.vertex("people"));
            vertices.put("Tag", GraphFixtures.mapping("tags", "id", null, null, null, null, Map.of("name", "name")));
            vertices.put("Doc", GraphFixtures.mapping("docs", null, null, null, null, null, Map.of("name", "name", "fraction", "fraction"), List.of("site", "local_id", "fraction"), null, null));
            var edges = new LinkedHashMap<String, Schema.Mapping>();
            edges.put("PT", GraphFixtures.mapping("pt", "id", "Person", "Tag", null, "target_id", Map.of(), null, List.of("source_site", "source_id"), null));
            edges.put("TD", GraphFixtures.mapping("td", null, "Tag", "Doc", "source_id", null, Map.of(), List.of("site", "local_id"), null, List.of("target_site", "target_id", "target_fraction")));
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(new Schema(vertices, edges)), 200);
                assertEquals("[[6]]", query(server, "MATCH (a) RETURN count(DISTINCT a)").toString());
                assertEquals("[[6]]", query(server, "MATCH (a)-[*0]->(b) RETURN count(DISTINCT a)").toString());
                String pattern = "MATCH p=(a {name:'a'})-[*1..2]->(b) WHERE ALL(n IN nodes(p) WHERE n.name IS NOT NULL) ";
                var rows = query(server, pattern + "RETURN p");
                assertEquals(2, rows.size());
                assertEquals("[[2]]", query(server, pattern + "RETURN count(DISTINCT b)").toString());
                String shortest = "MATCH (a:Person {name:'a'}),(b:Doc {name:'doc',fraction:1.230}),p=shortestPath((a)-[*]->(b)) RETURN p,length(p),b";
                var row = query(server, shortest).get(0);
                assertEquals(2, row.get(1).asInt());
                assertEquals("k1;3;8:文档:;19:" + A + "4:1.23", row.at("/2/id").asText());
                assertEquals(row.at("/2/elementId"), row.at("/0/vertices/2/elementId"));
                var direct = query(server, "MATCH p=(a:Person {name:'a'})-[:PT]->(t:Tag)-[:TD]->(d:Doc) RETURN p");
                assertEquals(row.get(0), direct.at("/0/0"));
            }
        });
    }

    @Test
    void publish_invalidTypesAndArity_preservesFileAndVersionAndRestoresCompositeSchema() throws Exception {
        withDatabase((url, setup) -> {
            populate(setup);
            setup.execute("CREATE TABLE unsupported (bucket INT,id DOUBLE,name VARCHAR(32)) DUPLICATE KEY(bucket) DISTRIBUTED BY HASH(bucket) BUCKETS 1 PROPERTIES ('replication_num'='1')");
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                byte[] saved = Files.readAllBytes(state.resolve("composite.json"));
                String valid = json.writeValueAsString(schema());
                for (String invalid : List.of(valid.replace("\"source_site\",\"source_id\"", "\"source_site\""),
                        valid.replace("\"source_site\",\"source_id\"", "\"source_id\",\"source_site\""),
                        valid.replace("\"site\",\"local_id\"", "\"site\",\"SITE\""),
                        valid.replace("\"site\",\"local_id\"", "\"site\",\"missing\""),
                        json.writeValueAsString(new Schema(Map.of("Bad", GraphFixtures.mapping("unsupported", "id", null, null, null, null, Map.of())), Map.of())))) {
                    request(server, "PUT", "schema", invalid, 400);
                    assertArrayEquals(saved, Files.readAllBytes(state.resolve("composite.json")));
                    assertEquals(1, request(server, "GET", "schema", "", 200).get("version").asInt());
                }
                assertEquals(4, query(server, "MATCH (n:Person) RETURN count(*)").at("/0/0").asInt());
            }
            try (var restarted = start(url)) {
                assertEquals(1, request(restarted, "GET", "schema", "", 200).get("version").asInt());
                assertEquals(4, query(restarted, "MATCH (n:Person) RETURN count(DISTINCT n)").at("/0/0").asInt());
            }
        });
    }

    @Test
    void quality_partialNullDuplicateDanglingAndIdentitySubset_countsFullKeysAndKeepsNullComponents() throws Exception {
        withDatabase((url, setup) -> {
            String suffix = " DUPLICATE KEY(site,local_id) DISTRIBUTED BY HASH(site,local_id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
            setup.execute("CREATE TABLE people (site VARCHAR(32),local_id LARGEINT,name VARCHAR(32))" + suffix);
            setup.execute("CREATE TABLE members LIKE people");
            setup.execute("CREATE TABLE relations (site VARCHAR(32),local_id LARGEINT,source_site VARCHAR(32),source_id LARGEINT,target_site VARCHAR(32),target_id LARGEINT,weight INT)" + suffix);
            setup.execute("INSERT INTO people VALUES ('a'," + A + ",'a'),('a'," + A + ",'dup'),('b'," + A + ",'b'),('a',NULL,'null'),(NULL," + A + ",'null')");
            setup.execute("INSERT INTO members VALUES ('a'," + A + ",'ok'),('wrong'," + A + ",'outside'),('a',NULL,'null')");
            setup.execute("INSERT INTO relations VALUES ('e',1,'a'," + A + ",'b'," + A + ",1),('e',1,'a'," + A + ",'b'," + A + ",1),"
                    + "('x',1,'missing'," + A + ",'b'," + A + ",1),('x',NULL,'a'," + A + ",'missing'," + A + ",1) ");
            try (var server = start(url)) {
                request(server, "PUT", "schema", json.writeValueAsString(schema()), 200);
                var report = request(server, "POST", "quality/check", "{\"maxExamples\":20}", 200);
                assertTrue(report.get("complete").asBoolean(), report.toString());
                assertFalse(report.get("valid").asBoolean());
                var expected = Map.of("Person:NULL_ID", 2, "Person:DUPLICATE_ID", 1, "Child:NULL_ID", 1,
                        "Child:DUPLICATE_ID", 0, "Child:IDENTITY_SUBSET", 1, "R:NULL_ID", 1, "R:DUPLICATE_ID", 1,
                        "R:DANGLING_SOURCE", 1, "R:DANGLING_TARGET", 1);
                for (var check : report.get("checks")) {
                    String key = check.get("label").asText() + ":" + check.get("rule").asText();
                    assertEquals(expected.get(key).intValue(), check.get("violations").asInt(), key);
                    if (check.get("violations").asInt() > 0) assertTrue(check.at("/examples/0/id").isArray());
                    if (key.equals("Person:NULL_ID")) {
                        for (var example : check.get("examples"))
                            assertTrue(example.get("id").get(0).isNull() || example.get("id").get(1).isNull());
                    }
                    if (key.equals("Person:DUPLICATE_ID")) assertEquals(A, check.at("/examples/0/id/1").asText());
                }
                assertEquals(1, report.get("version").asInt());
            }
        });
    }

    private static void enumerate(Vertex current, String direction, List<Edge> edges, List<Vertex> vertices, List<String> used, Set<Trail> output) {
        output.add(new Trail(List.copyOf(vertices), List.copyOf(used)));
        if (used.size() == 3) return;
        for (var edge : edges) {
            String key = edge.site + ":" + edge.id;
            if (used.contains(key)) continue;
            Vertex next = !direction.equals("IN") && edge.source.equals(current) ? edge.target : !direction.equals("OUT") && edge.target.equals(current) ? edge.source : null;
            if (next == null) continue;
            vertices.add(next);
            used.add(key);
            enumerate(next, direction, edges, vertices, used, output);
            vertices.removeLast();
            used.removeLast();
        }
    }

    private Trail trail(JsonNode path) {
        var vertices = new ArrayList<Vertex>();
        var edges = new ArrayList<String>();
        path.get("vertices").forEach(v -> vertices.add(new Vertex(v.at("/properties/site").asText(), v.at("/properties/localId").asText())));
        path.get("edges").forEach(e -> edges.add(edgeKey(e.get("id").asText())));
        return new Trail(vertices, edges);
    }

    private String edgeKey(String id) {
        // 独立解析本夹具字符串键首分量，校验期望身份而不依赖执行器选择路径。
        String prefix = "k1;2;";
        assertTrue(id.startsWith(prefix));
        int colon = id.indexOf(':', prefix.length());
        int length = Integer.parseInt(id.substring(prefix.length(), colon));
        String site = id.substring(colon + 1, colon + 1 + length);
        String numeric = id.substring(colon + 1 + length);
        return site + ":" + numeric.substring(numeric.indexOf(':') + 1);
    }

    private void checkEdgeEndpoints(JsonNode path, List<Edge> edges) {
        var identities = new HashMap<Vertex, String>();
        path.get("vertices").forEach(v -> identities.put(new Vertex(v.at("/properties/site").asText(), v.at("/properties/localId").asText()), v.get("elementId").asText()));
        for (var e : path.get("edges")) {
            String key = edgeKey(e.get("id").asText());
            var original = edges.stream().filter(value -> (value.site + ":" + value.id).equals(key)).findFirst().orElseThrow();
            assertEquals(identities.get(original.source), e.get("source").asText());
            assertEquals(identities.get(original.target), e.get("target").asText());
        }
    }

    private ServletWebServerApplicationContext start(String url) {
        return start(url, 512);
    }

    private ServletWebServerApplicationContext start(String url, int shortestBatchSize) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class,
                "--server.port=0", "--management.server.port=0", "--graph.http.username=", "--graph.http.password=", "--graph.bolt.port=0",
                "--graph.state-dir=" + state, "--graph.jdbc-url=" + url, "--graph.traversal.batch-size=2", "--graph.shortest.batch-size=" + shortestBatchSize,
                "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private JsonNode query(ServletWebServerApplicationContext server, String cypher) throws Exception {
        return request(server, "POST", "query", json.writeValueAsString(Map.of("cypher", cypher)), 200).get("rows");
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/graphs/composite/" + route))
                .header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(15)).method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
