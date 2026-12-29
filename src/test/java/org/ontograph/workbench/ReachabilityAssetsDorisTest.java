package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.GraphServerTest;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

/** 仅在现有Doris的随机库验证，不启动或变更FE/BE。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class ReachabilityAssetsDorisTest {
    @TempDir Path state;
    private final ObjectMapper json = new ObjectMapper();
    private static final String CALL = "CALL algo.reachability($options)";

    private String encode(Object value) throws Exception {
        return json.writeValueAsString(value);
    }

    private Map<String, Object> options(long version, int hops) {
        return Map.of("mappingVersion", version, "direction", "OUT", "maxHops", hops,
                "relationshipTypes", List.of("knows", "created"), "sources", List.of("v1", "v4").stream()
                        .map(id -> Map.of("elementId", ElementLookup.scope("example")
                                + GraphValue.elementId(false, "person", id))).toList());
    }

    private WorkbenchDocuments.Card card(String query, long version) throws Exception {
        return new WorkbenchDocuments.Card("impact", "影响范围", "example", null,
                encode(Map.of("options", options(version, 2))), "table", 12, 320, query, 1L, null, null);
    }

    @Test
    void assetsAndCards_executePinnedOptionsAndRequireExplicitVersionAndBindingReview() throws Exception {
        GraphServerTest.withDatabase((url, setup) -> {
            for (String sql : Files.readString(Path.of("examples/modern/doris.sql")).split(";"))
                if (!sql.isBlank()) setup.execute(sql);
            setup.execute("CREATE VIEW people_mirror AS SELECT * FROM people");
            var http = new WorkbenchDorisTest();
            http.state = state;
            String id = UUID.randomUUID().toString(), base = "/workbench/api/graphs/example";
            String query = base + "/queries/" + id;
            String board = base + "/dashboards/" + UUID.randomUUID(), bound = board + "/cards/impact";
            var content = new QueryAssets.Content("影响范围", null, CALL, Map.of("options",
                    new QueryAssets.Parameter(QueryAssets.Type.REACHABILITY_OPTIONS, true, encode(options(1, 2)))));
            try (var server = http.start(url)) {
                String schema = GraphFixtures.read(Path.of("examples/modern/schema.json"));
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=0", schema, true, 200);
                var saved = http.call(server, "PUT", query, encode(Map.of("expectedRevision", 0,
                        "mappingVersion", 1, "content", content)), true, 200);
                assertTrue(saved.at("/validation/bindings/vertices/person/properties").isEmpty());
                assertTrue(saved.at("/validation/bindings/edges/created/properties").isEmpty());
                String request = encode(Map.of("revision", 1, "mappingVersion", 1, "parameters", "{}"));
                assertEquals("READY", http.call(server, "POST", query + "/inspect", request, true, 200).path("status").asText());
                assertEquals(5, http.call(server, "POST", query + "/execute", request, true, 200).path("rows").size());
                var zero = encode(Map.of("revision", 1, "mappingVersion", 1,
                        "parameters", encode(Map.of("options", options(1, 0)))));
                assertEquals(2, http.call(server, "POST", query + "/execute", zero, true, 200).path("rows").size());
                http.call(server, "POST", query + "/execute", encode(Map.of("revision", 1, "mappingVersion", 1,
                        "parameters", "{\"options\":{\"maxHops\":0}}")), true, 400);
                http.call(server, "PUT", board, encode(Map.of("expectedRevision", 0,
                        "content", new WorkbenchDocuments.Dashboard("影响看板", List.of(card(id, 1))))), true, 200);
                assertEquals(5, http.call(server, "POST", bound + "/execute", "{\"expectedRevision\":1}", true, 200).path("rows").size());
                var changed = (ObjectNode) json.readTree(schema);
                ((ObjectNode) changed.at("/vertices/person")).put("table", "people_mirror");
                http.call(server, "PUT", "/graphs/example/schema?expectedVersion=1", changed.toString(), true, 200);
                String old = encode(Map.of("revision", 1, "mappingVersion", 2, "parameters", "{}"));
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", query + "/inspect", old, true, 200).path("status").asText());
                http.call(server, "POST", query + "/execute", old, true, 409);
                http.call(server, "POST", bound + "/execute", "{\"expectedRevision\":1}", true, 409);
                var updated = new LinkedHashMap<String, Object>(Map.of("revision", 1, "mappingVersion", 2,
                        "parameters", encode(Map.of("options", options(2, 2)))));
                var review = http.call(server, "POST", query + "/inspect", encode(updated), true, 200);
                assertEquals("REVIEW_REQUIRED", review.path("status").asText());
                http.call(server, "POST", query + "/execute", encode(updated), true, 409);
                updated.put("acceptedBinding", review.path("bindingDigest").asText());
                assertEquals(5, http.call(server, "POST", query + "/execute", encode(updated), true, 200).path("rows").size());
                http.call(server, "PUT", board, encode(Map.of("expectedRevision", 1,
                        "content", new WorkbenchDocuments.Dashboard("影响看板", List.of(card(id, 2))))), true, 200);
                var inspection = http.call(server, "POST", bound + "/inspect", "{}", true, 200);
                assertFalse(inspection.path("executable").asBoolean());
                http.call(server, "POST", bound + "/confirm", encode(Map.of("expectedRevision", 2,
                        "mappingVersion", 2, "bindingDigest", inspection.at("/query/bindingDigest").asText())), true, 200);
                assertEquals(2, http.call(server, "POST", bound + "/execute", "{\"expectedRevision\":3}", true, 200).path("version").asInt());
                setup.execute("CREATE OR REPLACE VIEW people_mirror AS SELECT CAST(person_id AS BIGINT) AS person_id, full_name, age FROM people");
                updated.remove("acceptedBinding");
                assertEquals("NEEDS_REPAIR", http.call(server, "POST", query + "/inspect", encode(updated), true, 200).path("status").asText());
                http.call(server, "POST", query + "/execute", encode(updated), true, 409);
            }
            try (var server = http.start(url)) {
                var saved = http.call(server, "GET", query + "?revision=1", "", true, 200);
                assertEquals(content.parameters().get("options").defaultJson(), saved.at("/content/parameters/options/defaultJson").asText());
                assertEquals(3, http.call(server, "GET", board, "", true, 200).path("revision").asInt());
            }
        });
    }
}
