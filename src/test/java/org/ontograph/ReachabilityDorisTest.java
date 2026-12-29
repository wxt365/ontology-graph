package org.ontograph;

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
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import io.micrometer.core.instrument.MeterRegistry;

import org.ontograph.bolt.BoltServer;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.ReachabilityProcedure;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class ReachabilityDorisTest {
    private static final String CALL = "CALL algo.reachability($options)";
    private static final String PROPERTIES = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')";
    private final ObjectMapper json = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS);
    private final HttpClient client = HttpClient.newHttpClient();
    @TempDir Path state;

    @Test
    void query_integerPairsKeepSignedKeysAndReadNewEdgesWithoutPackingTextTargets() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE people (id BIGINT NOT NULL) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("CREATE TABLE projects (id VARCHAR(40) NOT NULL) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("CREATE TABLE links (id BIGINT NOT NULL,src BIGINT,dst BIGINT) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("CREATE TABLE uses_text (id BIGINT NOT NULL,src BIGINT,dst VARCHAR(40)) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("INSERT INTO people VALUES (-9223372036854775808),(0),(9223372036854775807)");
            setup.execute("INSERT INTO projects VALUES ('1,2;')");
            setup.execute("INSERT INTO links VALUES (1,0,-9223372036854775808),(2,0,-9223372036854775808),(3,0,15)");
            setup.execute("INSERT INTO uses_text VALUES (1,0,'1,2;')");
            var schema = new Schema(Map.of(
                    "P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of()),
                    "T", GraphFixtures.mapping("projects", "id", null, null, null, null, Map.of())),
                    Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of()),
                            "U", GraphFixtures.mapping("uses_text", "id", "P", "T", "src", "dst", Map.of())));
            String scope = ElementLookup.scope("impact");
            String rootId = scope + GraphValue.elementId(false, "P", 0L);
            var options = new LinkedHashMap<String, Object>();
            options.put("mappingVersion", 1);
            options.put("sources", List.of(Map.of("elementId", rootId)));
            options.put("direction", "OUT");
            options.put("maxHops", 64);
            options.put("relationshipTypes", List.of("R"));
            var payload = Map.of("cypher", CALL, "parameters", Map.of("options", options));
            try (var server = start(url)) {
                request(server, "PUT", "schema", schema, 200);
                var first = request(server, "POST", "query", payload, 200).get("rows");
                assertEquals(2, first.size());
                assertEquals(scope + GraphValue.elementId(false, "P", Long.MIN_VALUE), first.at("/1/0").asText());
                setup.execute("INSERT INTO links VALUES (4,-9223372036854775808,9223372036854775807)");
                var second = request(server, "POST", "query", payload, 200).get("rows");
                assertEquals(3, second.size());
                assertEquals(scope + GraphValue.elementId(false, "P", Long.MAX_VALUE), second.at("/2/0").asText());
                assertEquals(2, second.at("/2/1").asInt());
                options.put("relationshipTypes", List.of("U"));
                var mixed = request(server, "POST", "query", payload, 200).get("rows");
                assertEquals(scope + GraphValue.elementId(false, "T", "1,2;"), mixed.at("/1/0").asText());
            }
        });
    }

    @Test
    void query_fixtureThroughRestAndBolt_matchesOracleAndRecoversAfterClientFailures() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            var fixture = new ReachabilityFixture();
            createFixture(fixture, setup);
            try (var server = start(url, "--graph.reachability.batch-size=1", "--graph.bolt.max-buffered-results=1");
                 var driver = driver(server); var session = driver.session(SessionConfig.forDatabase("impact"))) {
                request(server, "PUT", "schema", fixture.schema, 200);
                for (var test : fixture.document.get("cases")) {
                    var options = fixture.options(test);
                    var params = parameters(options);
                    var actual = request(server, "POST", "query", Map.of("cypher", CALL, "parameters", params), 200);
                    assertEquals(1, actual.get("version").asLong());
                    assertFalse(actual.get("truncated").asBoolean());
                    assertEquals(json.valueToTree(ReachabilityProcedure.COLUMNS), actual.get("columns"));
                    var expected = fixture.oracle(test);
                    assertEquals(fixture.expected(test), expected);
                    assertEquals(json.valueToTree(expected), actual.get("rows"), test.get("id").asText());
                    var result = session.run(CALL, params);
                    assertEquals(ReachabilityProcedure.COLUMNS, result.keys());
                    var rows = result.list(row -> List.<Object>of(row.get(0).asString(), row.get(1).asLong(), row.get(2).asString()));
                    assertEquals(expected, rows);
                    assertTrue(result.consume().notifications().isEmpty());
                }
                var options = fixture.options(fixture.document.get("cases").get(0));
                var params = parameters(options);
                var conflict = optionCopy(params); conflict.put("mappingVersion", 2);
                assertEquals("VERSION_CONFLICT", request(server, "POST", "query",
                        Map.of("cypher", CALL, "parameters", Map.of("options", conflict)), 409).get("code").asText());
                var versionError = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> session.run(CALL, Map.of("options", conflict)).consume());
                assertEquals("Neo.DatabaseError.Statement.ExecutionFailed", versionError.code());
                var missing = optionCopy(params);
                missing.put("sources", List.of(Map.of("elementId", ElementLookup.scope("impact") + GraphValue.elementId(false, "Supplier", "absent"))));
                assertEquals("ELEMENT_NOT_FOUND", request(server, "POST", "query",
                        Map.of("cypher", CALL, "parameters", Map.of("options", missing)), 404).get("code").asText());
                assertEquals("Neo.ClientError.Statement.EntityNotFound", assertThrows(ClientException.class,
                        () -> session.run(CALL, Map.of("options", missing)).consume()).code());
                for (String query : List.of("CALL algo.other($options)", CALL + " RETURN elementId", "MATCH (n:Supplier) RETURN n")) {
                    assertEquals("INVALID_QUERY", request(server, "POST", "query", Map.of("cypher", query, "parameters", params), 400).get("code").asText());
                    assertThrows(ClientException.class, () -> session.run(query, params).consume());
                }
                // 部分PULL后关闭session触发丢弃，再次RUN必须能获得唯一结果额度。
                try (var partial = driver.session(SessionConfig.builder().withDatabase("impact").withFetchSize(1).build())) {
                    assertTrue(partial.run(CALL, params).hasNext());
                }
                assertEquals(fixture.expected(fixture.document.get("cases").get(0)).size(), session.run(CALL, params).list().size());
                String executionId = UUID.randomUUID().toString();
                String executionPath = "/workbench/api/graphs/impact/executions/" + executionId;
                absoluteRequest(server, "PUT", executionPath, Map.of("path", "/graphs/impact/query"), 200, null);
                absoluteRequest(server, "POST", "/graphs/impact/query", Map.of("cypher", CALL, "parameters", params), 200, executionId);
                var summary = absoluteRequest(server, "GET", executionPath + "/summary", null, 200, null);
                assertEquals("SUCCEEDED", summary.at("/execution/state").asText());
                assertEquals("reachability", summary.at("/query/mode").asText());
                assertEquals("MULTI_SOURCE_REACHABILITY", summary.at("/query/reason").asText());
                assertEquals(2, summary.at("/query/work/seeds").asLong());
                assertEquals(7, summary.at("/query/work/states").asLong());
                assertEquals(2, summary.at("/query/layers").size());
                assertTrue(summary.at("/query/layers/0/completed").asBoolean());
                assertFalse(summary.toString().contains(fixture.id("s1")));
                assertEquals(summary, absoluteRequest(server, "GET", executionPath + "/summary", null, 200, null));
                absoluteRequest(server, "POST", "/graphs/impact/query", Map.of("cypher", CALL, "parameters", params), 409, executionId);
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
                assertEquals(0, server.getBean(MeterRegistry.class).get("ontograph.bolt.results.reserved").gauge().value());
            }
            try (var limited = start(url, "--graph.reachability.max-neighbors=1", "--graph.query.max-result-rows=2")) {
                var params = parameters(fixture.options(fixture.document.get("cases").get(0)));
                assertEquals("TRAVERSAL_LIMIT", request(limited, "POST", "query", Map.of("cypher", CALL, "parameters", params), 422).get("code").asText());
                var zero = optionCopy(params);
                zero.put("maxHops", 0);
                zero.put("sources", List.of(Map.of("elementId", fixture.id("s1")), Map.of("elementId", fixture.id("s2")), Map.of("elementId", fixture.id("a"))));
                assertEquals("RESULT_LIMIT", request(limited, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", zero)), 422).get("code").asText());
                zero.put("sources", List.of(Map.of("elementId", fixture.id("s1"))));
                assertEquals(1, request(limited, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", zero)), 200).get("rows").size());
                assertEquals(0, limited.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_compositeLargeIntAndAliasMembership_remainExactAndMissingPrimaryIsExcluded() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE people (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL) UNIQUE KEY(site,id)" + PROPERTIES);
            setup.execute("CREATE TABLE members (site VARCHAR(32) NOT NULL,id LARGEINT NOT NULL) UNIQUE KEY(site,id)" + PROPERTIES);
            setup.execute("CREATE TABLE relations (id BIGINT NOT NULL,ss VARCHAR(32),si LARGEINT,ts VARCHAR(32),ti LARGEINT) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("INSERT INTO people VALUES ('图:;',9223372036854775808),('图:;',9223372036854775809),('other',9223372036854775808)");
            setup.execute("INSERT INTO members VALUES ('图:;',9223372036854775808),('图:;',9223372036854775809),('orphan',9223372036854775810)");
            setup.execute("INSERT INTO relations VALUES (1,'图:;',9223372036854775808,'图:;',9223372036854775809),"
                    + "(2,'图:;',9223372036854775809,'orphan',9223372036854775810)");
            var primary = GraphFixtures.mapping("people", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var child = GraphFixtures.mapping("members", null, null, null, null, null, Map.of(), List.of("site", "id"), null, null);
            var edge = GraphFixtures.mapping("relations", "id", "C", "C", null, null, Map.of(), null, List.of("ss", "si"), List.of("ts", "ti"));
            var schema = new Schema(Map.of("P", primary, "C", child), Map.of("R", edge), Map.of("C", "P"));
            String start = compositeId("图:;", "9223372036854775808"), finish = compositeId("图:;", "9223372036854775809");
            try (var server = start(url); var driver = driver(server); var session = driver.session(SessionConfig.forDatabase("impact"))) {
                request(server, "PUT", "schema", schema, 200);
                var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "direction", "OUT", "maxHops", 3,
                        "sources", List.of(Map.of("elementId", start, "label", "P"), Map.of("elementId", start, "label", "C"))));
                var expected = List.of(List.of(start, 0L, start), List.of(finish, 1L, start));
                assertEquals(json.valueToTree(expected), request(server, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", options)), 200).get("rows"));
                assertEquals(expected, session.run(CALL, Map.of("options", options)).list(row -> List.<Object>of(row.get(0).asString(), row.get(1).asLong(), row.get(2).asString())));
                options.put("sources", List.of(Map.of("elementId", compositeId("other", "9223372036854775808"), "label", "C")));
                assertEquals("ELEMENT_NOT_FOUND", request(server, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", options)), 404).get("code").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    @Test
    void query_duplicateNativeSeeds_failAndReleaseConnectionForFollowingRequest() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE duplicate_people (id VARCHAR(32) NOT NULL) DUPLICATE KEY(id)" + PROPERTIES);
            setup.execute("CREATE TABLE unique_members (id VARCHAR(32) NOT NULL) UNIQUE KEY(id)" + PROPERTIES);
            setup.execute("INSERT INTO duplicate_people VALUES ('valid'),('duplicate'),('duplicate')");
            setup.execute("INSERT INTO unique_members VALUES ('valid'),('duplicate')");
            var primary = GraphFixtures.mapping("duplicate_people", "id", null, null, null, null, Map.of());
            var child = GraphFixtures.mapping("unique_members", "id", null, null, null, null, Map.of());
            var schema = new Schema(Map.of("P", primary, "C", child), Map.of(), Map.of("C", "P"));
            try (var server = start(url); var driver = driver(server); var session = driver.session(SessionConfig.forDatabase("impact"))) {
                request(server, "PUT", "schema", schema, 200);
                var options = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "direction", "OUT", "maxHops", 0,
                        "sources", List.of(Map.of("elementId", ElementLookup.scope("impact") + GraphValue.elementId(false, "P", "duplicate"), "label", "C"))));
                assertEquals("DORIS_ERROR", request(server, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", options)), 502).get("code").asText());
                assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> session.run(CALL, Map.of("options", options)).consume());
                options.put("sources", List.of(Map.of("elementId", ElementLookup.scope("impact") + GraphValue.elementId(false, "P", "valid"), "label", "C")));
                assertEquals(1, request(server, "POST", "query", Map.of("cypher", CALL, "parameters", Map.of("options", options)), 200).get("rows").size());
                assertEquals(1, session.run(CALL, Map.of("options", options)).list().size());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    private String compositeId(String site, String id) {
        return ElementLookup.scope("impact") + GraphValue.elementId(false, "P", new GraphKey.Tuple(List.of(site, id)));
    }

    private void createFixture(ReachabilityFixture fixture, Statement setup) throws Exception {
        for (var mapping : fixture.schema.vertices().values())
            setup.execute("CREATE TABLE " + mapping.table() + " (id VARCHAR(32) NOT NULL) UNIQUE KEY(id)" + PROPERTIES);
        for (var mapping : fixture.schema.edges().values())
            setup.execute("CREATE TABLE " + mapping.table() + " (id VARCHAR(64) NOT NULL,src VARCHAR(32),dst VARCHAR(32)) UNIQUE KEY(id)" + PROPERTIES);
        for (var vertex : fixture.vertices.values())
            setup.execute("INSERT INTO " + vertex.get("label").asText().toLowerCase(Locale.ROOT) + " VALUES ('" + vertex.get("id").asText() + "')");
        for (var edge : fixture.document.get("edges")) {
            String source = fixture.vertices.get(edge.get("source").asText()).get("id").asText();
            var target = fixture.vertices.get(edge.get("target").asText());
            String destination = target == null ? "missing" : target.get("id").asText();
            setup.execute("INSERT INTO " + edge.get("type").asText().toLowerCase(Locale.ROOT) + " VALUES ('" + edge.get("id").asText() + "','" + source + "','" + destination + "')");
        }
    }

    private Map<String, Object> optionCopy(Map<String, Object> params) {
        var result = new LinkedHashMap<String, Object>();
        ((Map<?, ?>) params.get("options")).forEach((key, value) -> result.put((String) key, value));
        return result;
    }

    private Map<String, Object> parameters(ReachabilityProcedure.Options options) {
        var sources = options.sources().stream().map(source -> Map.of("elementId", source.elementId())).toList();
        return Map.of("options", Map.of("mappingVersion", options.mappingVersion(), "sources", sources, "direction", options.direction().name(),
                "relationshipTypes", options.relationshipTypes(), "maxHops", options.maxHops()));
    }

    private Driver driver(ServletWebServerApplicationContext server) {
        return GraphDatabase.driver("bolt://127.0.0.1:" + server.getBean(BoltServer.class).port(), AuthTokens.none(), Config.builder().withFetchSize(1).build());
    }

    private ServletWebServerApplicationContext start(String url, String... extra) {
        var args = new ArrayList<>(List.of("--server.port=0", "--management.server.port=0", "--graph.bolt.port=0", "--graph.state-dir=" + state,
                "--graph.http.username=", "--graph.http.password=", "--graph.jdbc-url=" + url, "--graph.max-concurrent-queries=1",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        args.addAll(Arrays.asList(extra));
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, args.toArray(String[]::new));
    }

    private JsonNode request(ServletWebServerApplicationContext server, String method, String route, Object body, int status) throws Exception {
        return absoluteRequest(server, method, "/graphs/impact/" + route, body, status, null);
    }

    private JsonNode absoluteRequest(ServletWebServerApplicationContext server, String method, String path,
                                     Object body, int status, String executionId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path))
                .header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(15));
        if (executionId != null) builder.header("X-Ontograph-Execution-Id", executionId);
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = DorisRequestDiagnostics.send(server, client, request);
        assertEquals(status, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
