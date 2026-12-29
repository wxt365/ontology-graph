package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.*;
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

@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class DraftReviewDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    final HttpClient client = HttpClient.newHttpClient();
    final String base = "/workbench/api/graphs/example/";

    @Test
    void review_partialPreviewTypeValidationAndPublicationKeepFrozenAndPublishedStateSeparate() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            String modelId;
            try (var server = start(url)) {
                var source = draft("integer", false);
                save(server, 0, source);
                for (String route : List.of("draft/validate", "draft/preview", "draft/quality"))
                    call(server, "POST", base + route, "{}", false, 401);
                call(server, "GET", base + "draft/review?draftRevision=1", "", false, 401);
                for (String invalid : List.of("null", "{}", "{\"draftRevision\":\"1\"}", "{\"draftRevision\":1,\"target\":0,\"label\":\"person\"}", "{\"draftRevision\":1,\"target\":\"VERTEX\",\"label\":\"person\",\"limit\":101}", "{\"draftRevision\":1,\"target\":\"VERTEX\",\"label\":\"person\",\"cypher\":\"CREATE (n)\"}"))
                    call(server, "POST", base + "draft/preview", invalid, true, 400);
                var checked = call(server, "POST", base + "draft/validate", "{\"draftRevision\":1}", true, 200);
                assertTrue(checked.at("/report/valid").asBoolean(), checked.toString());
                modelId = checked.get("modelRevision").asText();
                var one = preview(server, 1, "VERTEX", "person", 1);
                assertEquals(1, one.get("rows").size());
                assertTrue(one.get("truncated").asBoolean());
                assertFalse(one.has("version"));
                assertEquals(modelId, one.get("modelRevision").asText());
                assertEquals("people", one.at("/mapping/table").asText());
                var all = preview(server, 1, "VERTEX", "person", 100);
                assertEquals(4, all.get("rows").size());
                assertFalse(all.get("truncated").asBoolean());
                assertEquals(identities(all), identities(preview(server, 1, "VERTEX", "person", 100)));
                var edges = preview(server, 1, "EDGE", "created", 1);
                assertEquals("path", edges.at("/rows/0/0/type").asText());
                assertTrue(edges.get("truncated").asBoolean());
                assertEquals(edges.at("/rows/0/0/vertices/0/elementId"), edges.at("/rows/0/0/edges/0/source"));
                assertEquals(edges.at("/rows/0/0/vertices/1/elementId"), edges.at("/rows/0/0/edges/0/target"));
                assertFalse(Files.exists(state.resolve("example.json")));
                assertFalse(Files.exists(state.resolve(".history")));
                assertFalse(Files.exists(state.resolve(".workbench/publications")));
                assertEquals(checked, call(server, "GET", base + "draft/review?draftRevision=1", "", true, 200).get("validation"));
                save(server, 1, draft("integer", true));
                call(server, "POST", base + "draft/preview", "{\"draftRevision\":1,\"target\":\"VERTEX\",\"label\":\"person\"}", true, 409);
                var partial = call(server, "POST", base + "draft/validate", "{\"draftRevision\":2}", true, 200);
                assertFalse(partial.at("/report/valid").asBoolean());
                assertEquals(4, preview(server, 2, "VERTEX", "person", 100).get("rows").size());
                var scopedQuality = call(server, "POST", base + "draft/quality", "{\"draftRevision\":2,\"options\":{\"vertices\":[\"person\"],\"edges\":[],\"checks\":[\"NULL_ID\"]}}", true, 200);
                assertTrue(scopedQuality.at("/report/valid").asBoolean());
                assertEquals(1, scopedQuality.at("/report/plannedChecks").asInt());
                save(server, 2, draft("string", false));
                var mismatch = call(server, "POST", base + "draft/validate", "{\"draftRevision\":3}", true, 200);
                assertFalse(mismatch.at("/report/valid").asBoolean());
                assertTrue(mismatch.toString().contains("PROPERTY_TYPE_MISMATCH"));
                preview(server, 3, "VERTEX", "software", 1);
                call(server, "POST", base + "draft/preview", "{\"draftRevision\":3,\"target\":\"VERTEX\",\"label\":\"person\"}", true, 400);
                String id = UUID.randomUUID().toString();
                var intent = call(server, "POST", base + "publications/" + id + "/prepare", "{\"draftRevision\":3}", true, 200);
                var invalidReview = call(server, "POST", base + "publications/" + id + "/review", json.writeValueAsString(Map.of("modelRevision", intent.get("modelRevision").asText())), true, 200);
                assertFalse(invalidReview.at("/report/canCommit").asBoolean());
                call(server, "POST", base + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", intent.get("modelRevision").asText(), "reviewDigest", invalidReview.get("digest").asText(), "acknowledgeImpact", true)), true, 409);
                assertFalse(Files.exists(state.resolve("example.json")));
                save(server, 3, draft("integer", false));
                var before = preview(server, 4, "VERTEX", "person", 100);
                String next = UUID.randomUUID().toString();
                var ready = call(server, "POST", base + "publications/" + next + "/prepare", "{\"draftRevision\":4}", true, 200);
                var validReview = call(server, "POST", base + "publications/" + next + "/review", json.writeValueAsString(Map.of("modelRevision", ready.get("modelRevision").asText())), true, 200);
                call(server, "POST", base + "publications/" + next, json.writeValueAsString(Map.of("modelRevision", ready.get("modelRevision").asText(), "reviewDigest", validReview.get("digest").asText(), "acknowledgeImpact", true)), true, 200);
                var normal = call(server, "POST", "/graphs/example/query", "{\"cypher\":\"MATCH (n:person) RETURN n LIMIT 100\"}", true, 200);
                assertEquals(identities(before).keySet(), identities(normal).keySet());
                identities(before).forEach((key, value) -> assertNotEquals(value, identities(normal).get(key), "预览与已发布元素身份不能混用"));
                byte[] published = Files.readAllBytes(state.resolve("example.json"));
                var broken = draft("integer", false);
                var vertices = new LinkedHashMap<>(broken.schema().vertices());
                var person = vertices.get("person");
                vertices.put("person", GraphFixtures.mapping("absent_table", person.id(), null, null, null, null, person.properties()));
                save(server, 4, new WorkbenchDocuments.Draft(0L, new Schema(vertices, broken.schema().edges()), broken.editor()));
                var invalid = call(server, "POST", base + "draft/validate", "{\"draftRevision\":5}", true, 200);
                assertFalse(invalid.at("/report/valid").asBoolean());
                assertTrue(invalid.toString().contains("INVALID_DORIS_MAPPING"));
                assertArrayEquals(published, Files.readAllBytes(state.resolve("example.json")));
                assertEquals(1, call(server, "GET", "/graphs/example/schema", "", true, 200).get("version").asInt());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            try (var server = start(url)) {
                var historical = call(server, "GET", base + "models/" + modelId + "/review", "", true, 200);
                assertEquals(1, historical.get("draftRevision").asInt());
                assertTrue(historical.at("/validation/report/valid").asBoolean());
                call(server, "GET", base + "draft/review?draftRevision=1", "", true, 409);
                call(server, "GET", base + "draft/review", "", true, 400);
            }
        });
    }

    @Test
    void quality_preciseIdsScopeAndPersistedReportRemainBoundToDraft() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            setup.execute("CREATE TABLE draft_bad (id LARGEINT NULL,name VARCHAR(64)) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES(\"replication_num\"=\"1\")");
            String large = "170141183460469231731687303715884105727";
            setup.execute("INSERT INTO draft_bad VALUES (NULL,'empty'),(" + large + ",'a'),(" + large + ",'b')");
            setup.execute("CREATE TABLE draft_types (id BIGINT,amount DECIMAL(20,4),flag BOOLEAN,day DATE,at_time DATETIME(6),label STRING,measure DOUBLE) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES(\"replication_num\"=\"1\")");
            setup.execute("INSERT INTO draft_types VALUES(1,1234567890123456.7890,TRUE,'2026-12-10','2026-12-10 12:34:56.123000','typed',1.25)");
            try (var server = start(url)) {
                var mapping = GraphFixtures.mapping("draft_bad", "id", null, null, null, null, Map.of("name", "name"));
                save(server, 0, new WorkbenchDocuments.Draft(0L, new Schema(Map.of("P", mapping), Map.of()), new WorkbenchDocuments.Editor(Map.of(), Map.of())));
                var report = call(server, "POST", base + "draft/quality", "{\"draftRevision\":1,\"options\":{\"checks\":[\"NULL_ID\",\"DUPLICATE_ID\"],\"maxExamples\":5}}", true, 200);
                assertTrue(report.at("/report/complete").asBoolean());
                assertFalse(report.at("/report/valid").asBoolean());
                assertTrue(report.toString().contains(large));
                assertEquals(1, report.at("/report/checks/0/violations").asInt());
                assertEquals(1, report.at("/report/checks/1/violations").asInt());
                assertEquals(report, call(server, "GET", base + "draft/review?draftRevision=1", "", true, 200).get("quality"));
                for (String options : List.of("{\"checks\":[0]}", "{\"timeoutMs\":\"5000\"}", "{\"maxChecks\":0}", "{\"vertices\":[0]}"))
                    call(server, "POST", base + "draft/quality", "{\"draftRevision\":1,\"options\":" + options + "}", true, 400);
                var none = call(server, "POST", base + "draft/quality", "{\"draftRevision\":1,\"options\":{\"vertices\":[],\"edges\":[]}}", true, 200);
                assertEquals(0, none.at("/report/plannedChecks").asInt());
                var properties = Map.of("amount", "amount", "flag", "flag", "day", "day", "at_time", "at_time", "label", "label", "measure", "measure");
                var info = new LinkedHashMap<String, WorkbenchDocuments.PropertyInfo>();
                for (var entry : Map.of("amount", "decimal", "flag", "boolean", "day", "date", "at_time", "datetime", "label", "string", "measure", "double").entrySet())
                    info.put(entry.getKey(), new WorkbenchDocuments.PropertyInfo(entry.getValue(), null, null));
                var typed = new WorkbenchDocuments.Draft(0L, new Schema(Map.of("T", GraphFixtures.mapping("draft_types", "id", null, null, null, null, properties)), Map.of()),
                        new WorkbenchDocuments.Editor(Map.of("T", new WorkbenchDocuments.Appearance(null, null, null, null, null, null, info)), Map.of()));
                save(server, 1, typed);
                var valid = call(server, "POST", base + "draft/validate", "{\"draftRevision\":2}", true, 200);
                assertTrue(valid.at("/report/valid").asBoolean(), valid.toString());
                var sample = preview(server, 2, "VERTEX", "T", 10);
                assertTrue(sample.at("/rows/0/0/properties/flag").isBoolean(), sample.toString());
                assertEquals(0, new java.math.BigDecimal("1234567890123456.7890").compareTo(sample.at("/rows/0/0/properties/amount").decimalValue()));
                var invalidKey = new WorkbenchDocuments.Draft(0L, new Schema(Map.of("B", GraphFixtures.mapping("draft_types", "flag", null, null, null, null, Map.of())), Map.of()), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
                save(server, 2, invalidKey);
                var keyReport = call(server, "POST", base + "draft/validate", "{\"draftRevision\":3}", true, 200);
                assertFalse(keyReport.at("/report/valid").asBoolean());
                assertTrue(keyReport.toString().contains("boolean"), keyReport.toString());
                assertFalse(Files.exists(state.resolve("example.json")));
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
        });
    }

    WorkbenchDocuments.Draft draft(String type, boolean incomplete) throws Exception {
        var source = GraphFixtures.load(Path.of("examples/modern/schema.json"));
        var vertices = new LinkedHashMap<>(source.vertices());
        if (incomplete) vertices.put("Unmapped", GraphFixtures.mapping("", "", null, null, null, null, Map.of()));
        return new WorkbenchDocuments.Draft(0L, new Schema(vertices, source.edges()), new WorkbenchDocuments.Editor(Map.of("person", new WorkbenchDocuments.Appearance(null, null, null, null, null, null, Map.of("age", new WorkbenchDocuments.PropertyInfo(type, null, null)))), Map.of()));
    }

    Map<String, String> identities(JsonNode response) {
        var values = new TreeMap<String, String>();
        for (var row : response.get("rows"))
            values.put(row.get(0).get("id").asText(), row.get(0).get("elementId").asText());
        return values;
    }

    JsonNode preview(ServletWebServerApplicationContext server, long revision, String target, String label, int limit) throws Exception {
        return call(server, "POST", base + "draft/preview", json.writeValueAsString(Map.of("draftRevision", revision, "target", target, "label", label, "limit", limit)), true, 200);
    }

    void save(ServletWebServerApplicationContext server, long expected, WorkbenchDocuments.Draft content) throws Exception {
        call(server, "PUT", base + "draft", json.writeValueAsString(Map.of("expectedRevision", expected, "content", content)), true, 200);
    }

    ServletWebServerApplicationContext start(String url) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, "--server.port=0", "--management.server.port=0", "--graph.bolt.enabled=false", "--graph.state-dir=" + state, "--graph.jdbc-url=" + url, "--graph.http.username=draft-test", "--graph.http.password=test-password", "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration", "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    JsonNode call(ServletWebServerApplicationContext server, String method, String path, String body, boolean auth, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path)).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json").method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (auth)
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("draft-test:test-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var response = org.ontograph.DorisRequestDiagnostics.send(server, client, request.build());
        assertEquals(status, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
