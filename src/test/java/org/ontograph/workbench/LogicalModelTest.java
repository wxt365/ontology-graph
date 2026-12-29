package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class LogicalModelTest {
    @TempDir
    Path state;
    final ObjectMapper json = Schema.strictMapper(new ObjectMapper());

    static String id(int n) {
        return "00000000-0000-4000-8000-" + String.format("%012d", n);
    }

    static LogicalModel.Element vertex(String name) {
        return new LogicalModel.Element(new LogicalModel.Details(name, "人员", "说明", "#126e65", 120.0, 180.0), "people", List.of("person_id"),
                Map.of(id(3), new LogicalModel.Property("name", "full_name", "string", "姓名", "", null)), Map.of(), null, null, null, null, null, null, null, null,
                "internal", GraphFixtures.database());
    }

    static LogicalModel model() {
        return new LogicalModel(1, Map.of(id(1), vertex("Person")), Map.of());
    }

    static LogicalModel.Element rename(LogicalModel.Element value, String name) {
        return new LogicalModel.Element(new LogicalModel.Details(name, value.details().displayName(), value.details().description(), value.details().color(), value.details().x(), value.details().y()),
                value.table(), value.idColumns(), value.properties(), value.candidateKeys(), value.selectedKey(), value.from(), value.to(), value.sourceColumns(), value.targetColumns(), value.identityParent(), value.inherits(), value.cardinality(),
                "internal", GraphFixtures.database());
    }

    @Test
    void save_unnamedElementsAndProperties_preservesStableIdsAndReportsOmittedProjection() throws Exception {
        var unnamed = new LogicalModel(1, Map.of(id(1), rename(vertex("P"), "")), Map.of());
        var draft = new WorkbenchDocuments.Draft(0L, null, null, unnamed);
        WorkbenchDocuments.validate(draft);
        assertTrue(draft.schema().vertices().isEmpty());
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, draft);
        var captured = store.capture("example", 1);
        assertEquals(draft, new WorkbenchStore(state, json).model("example", captured.id()).content());
        var physical = DraftInspection.inspect(draft.schema(), draft.editor(), null, System.nanoTime() + 1_000_000_000, new QueryCancellation());
        var report = LogicalModel.report(draft, physical);
        assertFalse(report.valid());
        assertTrue(report.issues().stream().anyMatch(issue -> issue.path().contains(id(1))));
        assertThrows(IllegalArgumentException.class, () -> LogicalModel.requirePublishable(draft));
        assertFalse(Files.exists(state.resolve("example.json")));
    }

    @Test
    void projection_renamedVertexAndProperty_keepsIdsAndReferencesAndSelectedCandidateOrder() throws Exception {
        var original = vertex("P");
        var candidate = new LogicalModel.CandidateKey("业务键", List.of("site", "person_id"));
        var source = new LogicalModel.Element(original.details(), original.table(), original.idColumns(), original.properties(), Map.of(id(4), candidate), id(4), null, null, null, null, null, null, null,
                "internal", GraphFixtures.database());
        var edge = new LogicalModel.Element(new LogicalModel.Details("R", null, null, null, null, null), "rel", List.of("edge_id"), Map.of(), Map.of(), null, id(1), id(1), List.of("ss", "si"), List.of("ts", "ti"), null, null, "many-to-many",
                "internal", GraphFixtures.database());
        var before = new LogicalModel(1, Map.of(id(1), source), Map.of(id(2), edge));
        var after = new LogicalModel(1, Map.of(id(1), rename(source, "Renamed")), before.edges());
        var first = LogicalModel.project(before);
        var second = LogicalModel.project(after);
        assertEquals(List.of("site", "person_id"), second.schema().vertices().get("Renamed").ids());
        assertEquals("Renamed", second.schema().edges().get("R").from());
        assertEquals(id(1), after.edges().get(id(2)).from());
        assertEquals(before.vertices().get(id(1)).properties().keySet(), after.vertices().get(id(1)).properties().keySet());
        assertTrue(PublicationReview.logicalDiff(before, after).stream().anyMatch(change -> change.path().equals("logical.vertices." + id(1) + ".details")));
        var broken = new LogicalModel(1, Map.of(), before.edges());
        assertFalse(LogicalModel.project(broken).issues().isEmpty());
        assertEquals("", LogicalModel.project(broken).schema().edges().get("R").from());
        assertThrows(IllegalArgumentException.class, () -> new WorkbenchDocuments.Draft(0L, first.schema(), first.editor(), after));
    }

    @Test
    void projection_inheritanceIsOnlyDeclaration_sharedIdentityRequiresExplicitSettingAndCyclesBlock() {
        var parent = vertex("P");
        var child = new LogicalModel.Element(new LogicalModel.Details("C", null, null, null, null, null), "members", List.of("person_id"), Map.of(), Map.of(), null, null, null, null, null, null, id(1), null,
                "internal", GraphFixtures.database());
        var declaration = new LogicalModel(1, Map.of(id(1), parent, id(2), child), Map.of());
        assertTrue(LogicalModel.project(declaration).schema().identityLabels().isEmpty());
        var shared = new LogicalModel.Element(child.details(), child.table(), child.idColumns(), child.properties(), child.candidateKeys(), null, null, null, null, null, id(1), id(1), null,
                "internal", GraphFixtures.database());
        assertEquals(Map.of("C", "P"), LogicalModel.project(new LogicalModel(1, Map.of(id(1), parent, id(2), shared), Map.of())).schema().identityLabels());
        var cycle = new LogicalModel.Element(parent.details(), parent.table(), parent.idColumns(), parent.properties(), parent.candidateKeys(), null, null, null, null, null, null, id(2), null,
                "internal", GraphFixtures.database());
        assertTrue(LogicalModel.project(new LogicalModel(1, Map.of(id(1), cycle, id(2), child), Map.of())).issues().stream().anyMatch(issue -> issue.message().contains("循环")));
    }

    @Test
    void validate_duplicateIdsMalformedContainersAndEnumValues_failWhileBlankNamesRemainSavable() throws Exception {
        String valid = json.writeValueAsString(model());
        for (String invalid : List.of(valid.replace("\"formatVersion\":1", "\"formatVersion\":2"), valid.replace(id(3), id(1)), valid.replace("\"enumValues\":null", "\"enumValues\":[\"x\",\"x\"]"), valid.replace("\"enumValues\":null", "\"enumValues\":[1]"), valid.replace("\"enumValues\":null", "\"enumValues\":[\"x\"]")))
            assertThrows(Exception.class, () -> {
                var value = json.readValue(invalid, LogicalModel.class);
                LogicalModel.validate(value);
            });
        var properties = new LinkedHashMap<>(model().vertices().get(id(1)).properties());
        var element = vertex("P");
        var immutable = new LogicalModel.Element(element.details(), element.table(), element.idColumns(), properties, Map.of(), null, null, null, null, null, null, null, null,
                "internal", GraphFixtures.database());
        properties.clear();
        assertEquals(1, immutable.properties().size());
        assertThrows(UnsupportedOperationException.class, () -> immutable.properties().clear());
    }

    @Test
    void legacyModel_readAndHash_matchLiteralOldFormatWithoutNewNullFields() throws Exception {
        String content = "{\"baseVersion\":0,\"editor\":{\"edges\":{},\"vertices\":{}},\"schema\":{\"edges\":{},\"identityLabels\":{},\"vertices\":{\"Person\":{\"dst\":null,\"from\":null,\"id\":\"\",\"properties\":{},\"src\":null,\"table\":\"\",\"to\":null}}}}";
        String snapshot = "{\"content\":" + content + ",\"draftRevision\":1}";
        String expected = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(StandardCharsets.UTF_8)));
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, json.readValue(content, WorkbenchDocuments.Draft.class));
        assertEquals(expected, store.capture("example", 1).id());
        var old = state.resolve(".workbench/models/example/" + expected + ".json");
        Files.writeString(old, "{\"content\":" + content + ",\"draftRevision\":1,\"id\":\"" + expected + "\"}");
        assertNull(store.model("example", expected).content().logical());
        assertFalse(json.writeValueAsString(new WorkbenchDocuments.PropertyInfo("string", null, null)).contains("enumValues"));
        String withProperties = "{\"baseVersion\":0,\"editor\":{\"edges\":{},\"vertices\":{\"Person\":{\"cardinality\":null,\"color\":null,\"description\":null,\"displayName\":null,\"properties\":{\"name\":{\"description\":null,\"type\":\"string\",\"unit\":null}},\"x\":null,\"y\":null}}},\"schema\":{\"edges\":{},\"identityLabels\":{},\"vertices\":{\"Person\":{\"catalog\":\"internal\",\"database\":\"graph_demo\",\"dst\":null,\"from\":null,\"id\":\"id\",\"properties\":{\"name\":\"full_name\"},\"src\":null,\"table\":\"people\",\"to\":null}}}}";
        String previous = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(("{\"content\":" + withProperties + ",\"draftRevision\":1}").getBytes(StandardCharsets.UTF_8)));
        var other = new WorkbenchStore(state.resolve("properties"), json);
        other.draft("example", 0, json.readValue(withProperties, WorkbenchDocuments.Draft.class));
        assertEquals(previous, other.capture("example", 1).id());
    }
}
