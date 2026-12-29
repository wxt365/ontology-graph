package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class ReachabilityAssetsTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private static final String CALL = "CALL algo.reachability($options)";

    private Map<String, Object> options(String graph, String label, long version) {
        return new LinkedHashMap<>(Map.of("mappingVersion", version,
                "sources", new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("elementId",
                        ElementLookup.scope(graph) + GraphValue.elementId(false, label, "1"))))),
                "direction", "OUT", "maxHops", 2));
    }

    private QueryAssets.Content content(Object options) throws Exception {
        return new QueryAssets.Content("影响范围", null, CALL, Map.of("options",
                new QueryAssets.Parameter(QueryAssets.Type.REACHABILITY_OPTIONS, true, json.writeValueAsString(options))));
    }

    @Test
    void parameters_defaultsAndWholeOverridesKeepExactVersionAndImmutableSnapshot() throws Exception {
        var options = options("example", "person", 9007199254740993L);
        var content = content(options);
        QueryAssets.validate(content, json);
        var restored = QueryAssets.resolve(content, Map.of(), json, false);
        assertEquals(9007199254740993L, ((Map<?, ?>) restored.get("options")).get("mappingVersion"));
        var override = options("example", "person", 2);
        var values = QueryAssets.resolve(content, Map.of("options", override), json, false);
        override.put("direction", "IN");
        assertEquals("OUT", ((Map<?, ?>) values.get("options")).get("direction"));
        assertEquals(2L, ((Map<?, ?>) values.get("options")).get("mappingVersion"));
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(content,
                Map.of("options", Map.of("maxHops", 0)), json, false), "不递归合并不完整的覆盖参数");
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(content,
                Map.of("other", options), json, false));
    }

    @Test
    void declaration_rejectsGenericObjectsUnknownFieldsNullAndInvalidDefaults() throws Exception {
        var options = options("example", "person", 1);
        for (Object bad : List.of(Map.of("arbitrary", 1), List.of(options), "{}"))
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(content(bad), json));
        var nullable = new LinkedHashMap<>(options);
        nullable.put("direction", null);
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(content(nullable), json));
        var fractional = new LinkedHashMap<>(options);
        fractional.put("maxHops", 1.0);
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(content(fractional), json));
        var parameter = content(options).parameters();
        for (String cypher : List.of("MATCH (n:person) RETURN n", "CALL other.run($options)", CALL + " YIELD elementId"))
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(
                    new QueryAssets.Content("x", null, cypher, parameter), json));
        for (var invalid : List.of(new QueryAssets.Parameter(QueryAssets.Type.REACHABILITY_OPTIONS, true, null),
                new QueryAssets.Parameter(QueryAssets.Type.REACHABILITY_OPTIONS, false, json.writeValueAsString(options))))
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(
                    new QueryAssets.Content("x", null, CALL, Map.of("options", invalid)), json));
        var large = new LinkedHashMap<>(options);
        large.put("sources", Collections.nCopies(129, ((List<?>) options.get("sources")).getFirst()));
        assertDoesNotThrow(() -> QueryAssets.validate(content(large), json), "文档不按实例128默认上限判损坏");
    }

    @Test
    void bindings_tracksSelectedTopologyAndIdentityKeysWithoutUnusedProperties() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var options = options("example", "person", 1);
        options.put("relationshipTypes", List.of("knows"));
        var bindings = ReachabilityAssets.bindings("example", schema, ReachabilityAssets.validateValue(options));
        assertEquals(Set.of("person"), bindings.vertices().keySet());
        assertEquals(Set.of("knows"), bindings.edges().keySet());
        assertTrue(bindings.vertices().get("person").properties().isEmpty());
        assertTrue(bindings.edges().get("knows").properties().isEmpty());
        assertEquals(schema.vertices().get("person").ids(), bindings.vertices().get("person").ids());
        options.remove("relationshipTypes");
        assertEquals(schema.edges().keySet(), ReachabilityAssets.bindings("example", schema,
                ReachabilityAssets.validateValue(options)).edges().keySet());
        assertThrows(IllegalArgumentException.class, () -> ReachabilityAssets.bindings("other", schema,
                ReachabilityAssets.validateValue(options)));
    }

    @Test
    void cards_onlyFixedProcessOrBoundRevisionAcceptsStructuredOptions() throws Exception {
        var values = json.writeValueAsString(Map.of("options", options("example", "person", 1)));
        for (String cypher : List.of(CALL, "MATCH (n:person) RETURN n")) {
            var card = new WorkbenchDocuments.Card("a", "影响", "example", cypher, values, "table", 12, 320);
            var board = new WorkbenchDocuments.Dashboard("看板", List.of(card));
            if (cypher.equals(CALL)) WorkbenchDocuments.validate(board, json);
            else assertThrows(IllegalArgumentException.class, () -> WorkbenchDocuments.validate(board, json));
        }
        var card = new WorkbenchDocuments.Card("a", "影响", "example", null, values, "table", 12, 320,
                UUID.randomUUID().toString(), 1L, null, null);
        WorkbenchDocuments.validate(new WorkbenchDocuments.Dashboard("看板", List.of(card)), json);
        var invalid = new WorkbenchDocuments.Card("b", "影响", "example", CALL,
                "{\"options\":{\"arbitrary\":1}}", "table", 12, 320);
        assertThrows(IllegalArgumentException.class, () -> WorkbenchDocuments.validate(
                new WorkbenchDocuments.Dashboard("看板", List.of(invalid)), json));
    }

    @Test
    void storage_restartAndSnapshotRequireNewReaderWithoutRewritingHistoricalDefaults() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        var schema = new MappingStore(fixture.state(), json).current(MetadataMigrationTest.GRAPH).schema();
        var store = new WorkbenchStore(fixture.state(), json);
        var existing = store.query(MetadataMigrationTest.GRAPH, fixture.query());
        store.query(MetadataMigrationTest.GRAPH, fixture.query(), existing.revision(), existing.content(), existing.validation());
        String id = UUID.randomUUID().toString();
        var content = content(options(MetadataMigrationTest.GRAPH, "V", 1));
        store.query(MetadataMigrationTest.GRAPH, id, 0, content, new QueryAssets.Validation(1, schema, Map.of()));
        assertEquals(content, new WorkbenchStore(fixture.state(), json).query(MetadataMigrationTest.GRAPH, id, 1).content());
        MetadataMaintenance.freezeFile(fixture.state(), MetadataMigrationTest.TOKEN);
        Path bundle = root.resolve("bundle");
        MetadataSnapshots.exportFile(fixture.state(), bundle, MetadataMigrationTest.TOKEN);
        var review = MetadataSnapshots.reviewImport(bundle);
        assertEquals(List.of(SourceRef.CAPABILITY, ReachabilityAssets.CAPABILITY), review.requiredCapabilities());
        Path restored = root.resolve("restored");
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(bundle, restored, MetadataMigrationTest.TOKEN));
        MetadataSnapshots.importFile(bundle, restored, MetadataMigrationTest.TOKEN,
                new MetadataSnapshots.ImportApproval(review.snapshot().digest(), Set.of(SourceRef.CAPABILITY, ReachabilityAssets.CAPABILITY)));
        assertEquals(content, new WorkbenchStore(restored, json).query(MetadataMigrationTest.GRAPH, id, 1).content());
        Path planFile = root.resolve("plan.json"), expired = root.resolve("expired");
        var plan = MetadataSnapshots.expirationPlan(bundle, planFile, 1, UUID.randomUUID().toString(), "2026-12-16T00:00:00Z");
        MetadataSnapshots.expire(bundle, planFile, expired, plan.digest());
        assertEquals(List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY, ReachabilityAssets.CAPABILITY),
                MetadataSnapshots.reviewImport(expired).requiredCapabilities(), "离线到期变换保留全部读取要求");
        var expiredReview = MetadataSnapshots.reviewImport(expired);
        Path cliTarget = root.resolve("cli-target");
        org.ontograph.metadata.storage.MetadataMigration.main(new String[]{"file-import-confirmed", expired.toString(),
                cliTarget.toString(), MetadataMigrationTest.TOKEN, expiredReview.snapshot().digest(),
                String.join(",", expiredReview.requiredCapabilities())});
        assertEquals(content, new WorkbenchStore(cliTarget, json).query(MetadataMigrationTest.GRAPH, id, 1).content());
    }

    @Test
    void snapshot_standaloneAlgorithmCardAlsoRequiresCompatibleReader() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        var card = new WorkbenchDocuments.Card("impact", "影响范围", MetadataMigrationTest.GRAPH, CALL,
                json.writeValueAsString(Map.of("options", options(MetadataMigrationTest.GRAPH, "V", 1))), "table", 12, 320);
        new WorkbenchStore(fixture.state(), json).board(MetadataMigrationTest.GRAPH, "default", 0,
                new WorkbenchDocuments.Dashboard("影响", List.of(card)));
        MetadataMaintenance.freezeFile(fixture.state(), MetadataMigrationTest.TOKEN);
        Path bundle = root.resolve("bundle");
        MetadataSnapshots.exportFile(fixture.state(), bundle, MetadataMigrationTest.TOKEN);
        assertEquals(List.of(SourceRef.CAPABILITY, ReachabilityAssets.CAPABILITY), MetadataSnapshots.reviewImport(bundle).requiredCapabilities());
    }
}
