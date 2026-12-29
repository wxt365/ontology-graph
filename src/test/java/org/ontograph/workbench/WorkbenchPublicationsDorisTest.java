package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import org.ontograph.GraphServer;
import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Doris/HTTP 验证完整模型修订、幂等发布、历史恢复及严格错误边界。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class WorkbenchPublicationsDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final HttpClient client = HttpClient.newHttpClient();
    final String id = "00000000-0000-4000-8000-000000000001", other = "00000000-0000-4000-8000-000000000002";

    @Test
    void publication_frozenModelIdempotentRetryAndHistory_surviveRestartAndDetectCorruption() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
            String modelId;
            try (var server = start(url)) {
                var api = "/workbench/api/graphs/example/";
                var draft = new WorkbenchDocuments.Draft(0L, GraphFixtures.load(Path.of("examples/modern/schema.json")), new WorkbenchDocuments.Editor(Map.of("person", new WorkbenchDocuments.Appearance("人员", "版本一说明", "#126e65", 120.5, 240.0, null, Map.of())), Map.of()));
                call(server, "POST", api + "publications/" + id + "/prepare", "{}", true, 400);
                call(server, "POST", api + "publications/" + id + "/prepare", "{\"draftRevision\":\"1\"}", true, 400);
                call(server, "POST", api + "publications/" + id + "/prepare", "{\"draftRevision\":1}", false, 401);
                call(server, "GET", api + "models/" + "a".repeat(64), "", false, 401);
                call(server, "GET", api + "publications/" + id, "", false, 401);
                call(server, "GET", api + "versions/1/model", "", false, 401);
                call(server, "GET", api + "publications/" + id, "", true, 404);
                call(server, "PUT", api + "draft", json.writeValueAsString(Map.of("expectedRevision", 0, "content", draft)), true, 200);
                var prepared = call(server, "POST", api + "publications/" + id + "/prepare", "{\"draftRevision\":1}", true, 200);
                modelId = prepared.get("modelRevision").asText();
                assertEquals(64, modelId.length());
                assertEquals(1, prepared.get("draftRevision").asInt());
                assertEquals(prepared, call(server, "POST", api + "publications/" + id + "/prepare", "{\"draftRevision\":1}", true, 200));
                assertEquals("PREPARED", call(server, "GET", api + "publications/" + id, "", true, 200).get("status").asText());
                call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", "b".repeat(64))), true, 409);
                call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", modelId)), true, 409);
                var review = call(server, "POST", api + "publications/" + id + "/review", json.writeValueAsString(Map.of("modelRevision", modelId)), true, 200);
                var committed = call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", modelId, "reviewDigest", review.get("digest").asText(), "acknowledgeImpact", true)), true, 200);
                assertEquals("COMMITTED", committed.get("status").asText());
                assertEquals(1, committed.get("version").asInt());
                call(server, "PUT", "/graphs/example/schema?expectedVersion=1", schema, true, 200);
                assertEquals(committed, call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", modelId)), true, 200));
                assertEquals(2, call(server, "GET", "/graphs/example/schema", "", true, 200).get("version").asInt());
                var historical = call(server, "GET", api + "versions/1/model", "", true, 200);
                assertEquals("人员", historical.at("/content/editor/vertices/person/displayName").asText());
                assertEquals(1, historical.at("/content/baseVersion").asInt());
                var legacy = call(server, "GET", api + "versions/2/model", "", true, 200);
                assertTrue(legacy.get("modelRevision").isNull());
                assertTrue(legacy.at("/content/editor/vertices").isEmpty());
                var edited = new WorkbenchDocuments.Draft(2L, draft.schema(), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
                call(server, "PUT", api + "draft", json.writeValueAsString(Map.of("expectedRevision", 1, "content", edited)), true, 200);
                call(server, "POST", api + "publications/" + id + "/prepare", "{\"draftRevision\":2}", true, 409);
                call(server, "POST", api + "publications/" + other + "/prepare", "{\"draftRevision\":2}", true, 200);
                var page = call(server, "GET", api + "publications?limit=1", "", true, 200);
                assertEquals(id, page.at("/items/0/publicationId").asText());
                assertEquals(id, page.get("nextAfter").asText());
                assertEquals(other, call(server, "GET", api + "publications?limit=1&after=" + id, "", true, 200).at("/items/0/publicationId").asText());
                assertEquals("版本一说明", call(server, "GET", api + "models/" + modelId, "", true, 200).at("/content/editor/vertices/person/description").asText());
                call(server, "GET", api + "models/invalid", "", true, 400);
                call(server, "POST", api + "publications/" + id, "{\"modelRevision\":true}", true, 400);
            }
            try (var server = start(url)) {
                String api = "/workbench/api/graphs/example/";
                assertEquals(1, call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", modelId)), true, 200).get("version").asInt());
                assertEquals(2, call(server, "GET", "/graphs/example/schema", "", true, 200).get("version").asInt());
                Path file = state.resolve(".workbench/models/example/" + modelId + ".json");
                String original = Files.readString(file);
                Files.writeString(file, "{");
                // 提交仍可确认，模型不可读必须报告存储错误，不能退回最新草稿伪造成功。
                assertEquals("COMMITTED", call(server, "GET", api + "publications/" + id, "", true, 200).get("status").asText());
                assertEquals(1, call(server, "POST", api + "publications/" + id, json.writeValueAsString(Map.of("modelRevision", modelId)), true, 200).get("version").asInt());
                assertEquals("IO_ERROR", call(server, "GET", api + "models/" + modelId, "", true, 500).get("code").asText());
                call(server, "GET", api + "versions/1/model", "", true, 500);
                Files.writeString(file, original);
                assertEquals("人员", call(server, "GET", api + "versions/1/model", "", true, 200).at("/content/editor/vertices/person/displayName").asText());
            }
        });
    }

    ServletWebServerApplicationContext start(String url) {
        return (ServletWebServerApplicationContext) SpringApplication.run(GraphServer.class, "--server.port=0", "--management.server.port=0", "--graph.bolt.enabled=false", "--graph.state-dir=" + state, "--graph.jdbc-url=" + url,
                "--graph.http.username=publication-test", "--graph.http.password=test-password", "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration", "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    JsonNode call(ServletWebServerApplicationContext server, String method, String path, String body, boolean authenticated, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path)).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authenticated)
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("publication-test:test-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
}
