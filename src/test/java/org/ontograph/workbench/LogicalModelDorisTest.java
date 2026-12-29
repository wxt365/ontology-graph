package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.GraphServerTest;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 完整逻辑模型、投影、冻结发布与历史恢复在真实HTTP/Doris的边界。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class LogicalModelDorisTest {
    @TempDir
    Path state;
    final ObjectMapper json = Schema.strictMapper(new ObjectMapper());

    @Test
    void logical_incompleteModelCannotPublish_completedModelAndHistoryKeepStableReferences() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            var http = new WorkbenchDorisTest();
            http.state = state;
            try (var server = http.start(url)) {
                String base = "/workbench/api/graphs/example", vertex = LogicalModelTest.id(1), property = LogicalModelTest.id(3), publication = LogicalModelTest.id(900);
                var incomplete = new LogicalModel(1, Map.of(vertex, LogicalModelTest.rename(LogicalModelTest.vertex("P"), "")), Map.of());
                String save = json.writeValueAsString(Map.of("expectedRevision", 0, "content", Map.of("baseVersion", 0, "logical", incomplete)));
                http.call(server, "PUT", base + "/draft", save, false, 401);
                var saved = http.call(server, "PUT", base + "/draft", save, true, 200);
                assertTrue(saved.at("/content/schema/vertices").isEmpty());
                assertTrue(saved.at("/content/logical/vertices").has(vertex));
                var validated = http.call(server, "POST", base + "/draft/validate", "{\"draftRevision\":1}", true, 200);
                assertFalse(validated.at("/report/valid").asBoolean());
                assertTrue(validated.at("/report/issues").toString().contains(vertex));
                var prepared = http.call(server, "POST", base + "/publications/" + publication + "/prepare", "{\"draftRevision\":1}", true, 200);
                String revision = prepared.get("modelRevision").asText();
                var report = http.call(server, "POST", base + "/publications/" + publication + "/review", json.writeValueAsString(Map.of("modelRevision", revision)), true, 200);
                assertFalse(report.at("/report/canCommit").asBoolean());
                http.call(server, "POST", base + "/publications/" + publication, json.writeValueAsString(Map.of("modelRevision", revision, "reviewDigest", report.get("digest").asText(), "acknowledgeImpact", true)), true, 400);
                http.call(server, "GET", "/graphs/example/schema", "", true, 404);
                var original = LogicalModelTest.vertex("Person");
                var completeElement = new LogicalModel.Element(original.details(), original.table(), List.of("ignored_unselected"),
                        Map.of(property, new LogicalModel.Property("name", "full_name", "enum", "姓名", "", List.of("marko", "josh"), "人员姓名")),
                        Map.of(LogicalModelTest.id(4), new LogicalModel.CandidateKey("人员标识", List.of("person_id"))), LogicalModelTest.id(4), null, null, null, null, null, null, null,
                "internal", GraphFixtures.database());
                var complete = new LogicalModel(1, Map.of(vertex, completeElement), Map.of());
                var document = new WorkbenchDocuments.Draft(0L, null, null, complete);
                var payload = Map.of("expectedRevision", 1, "content", document);
                var updated = http.call(server, "PUT", base + "/draft", json.writeValueAsString(payload), true, 200);
                assertEquals("person_id", updated.at("/content/schema/vertices/Person/idColumns/0").asText());
                assertEquals("人员姓名", updated.at("/content/editor/vertices/Person/properties/name/displayName").asText());
                http.call(server, "PUT", base + "/draft", json.writeValueAsString(payload), true, 409);
                String raw = json.writeValueAsString(Map.of("expectedRevision", 2, "content", document));
                for (String invalid : List.of(raw.replace("\"formatVersion\":1", "\"formatVersion\":\"1\""), raw.replace("\"enumValues\":[\"marko\",\"josh\"]", "\"enumValues\":[1]"))) {
                    assertNotEquals(raw, invalid);
                    http.call(server, "PUT", base + "/draft", invalid, true, 400);
                }
                var tampered = json.readTree(raw);
                ((com.fasterxml.jackson.databind.node.ObjectNode) tampered.at("/content/schema/vertices/Person")).put("table", "other");
                http.call(server, "PUT", base + "/draft", tampered.toString(), true, 400);
                String second = LogicalModelTest.id(901);
                var secondIntent = http.call(server, "POST", base + "/publications/" + second + "/prepare", "{\"draftRevision\":2}", true, 200);
                String model = secondIntent.get("modelRevision").asText();
                var validReport = http.call(server, "POST", base + "/publications/" + second + "/review", json.writeValueAsString(Map.of("modelRevision", model)), true, 200);
                assertTrue(validReport.at("/report/canCommit").asBoolean(), validReport.toString());
                assertTrue(validReport.at("/report/changes").toString().contains("logical.vertices." + vertex));
                http.call(server, "POST", base + "/publications/" + second, json.writeValueAsString(Map.of("modelRevision", model, "reviewDigest", validReport.get("digest").asText(), "acknowledgeImpact", true)), true, 200);
                assertEquals(4, http.call(server, "POST", "/graphs/example/query", "{\"cypher\":\"MATCH (n:Person) RETURN count(n)\"}", true, 200).at("/rows/0/0").asInt(), "枚举声明不能静默过滤其他真实姓名");
                var history = http.call(server, "GET", base + "/versions/1/model", "", true, 200);
                assertEquals(complete, json.treeToValue(history.at("/content/logical"), LogicalModel.class));
                assertEquals(1, history.at("/content/baseVersion").asInt());
                var renamed = new LogicalModel(1, Map.of(vertex, LogicalModelTest.rename(completeElement, "Human")), Map.of());
                http.call(server, "PUT", base + "/draft", json.writeValueAsString(Map.of("expectedRevision", 2, "content", new WorkbenchDocuments.Draft(1L, null, null, renamed))), true, 200);
                assertEquals("Person", http.call(server, "GET", base + "/models/" + model, "", true, 200).at("/content/logical/vertices/" + vertex + "/details/name").asText());
                assertEquals(0, server.getBean(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections());
            }
            var reopened = new WorkbenchStore(state, json);
            assertEquals("Human", reopened.draft("example").content().logical().vertices().get(LogicalModelTest.id(1)).details().name());
        });
    }
}
