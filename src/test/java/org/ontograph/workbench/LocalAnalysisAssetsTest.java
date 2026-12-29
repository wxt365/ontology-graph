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
import org.ontograph.metadata.storage.FileReaderFloor;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.LocalGraphProcedures.Kind;

import static org.junit.jupiter.api.Assertions.*;

class LocalAnalysisAssetsTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();

    Map<String, Object> options(Kind kind, String graph, String label) {
        var endpoint = new LinkedHashMap<String, Object>(Map.of("elementId", ElementLookup.scope(graph)
                + GraphValue.elementId(false, label, "1")));
        var result = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1L, "relationshipTypes", List.of("R")));
        if (kind == Kind.CYCLE) result.put("vertices", new ArrayList<>(List.of(endpoint)));
        else {
            result.put("direction", "OUT");
            result.put("pairs", new ArrayList<>(List.of(Map.of("left", endpoint, "right", endpoint))));
        }
        return result;
    }

    QueryAssets.Content content(Kind kind, Object options) throws Exception {
        String call = kind == Kind.JACCARD ? "jaccard" : "cycleDetection";
        var type = kind == Kind.JACCARD ? QueryAssets.Type.JACCARD_OPTIONS : QueryAssets.Type.CYCLE_OPTIONS;
        return new QueryAssets.Content("分析", null, "CALL algo." + call + "($input)",
                Map.of("input", new QueryAssets.Parameter(type, true, json.writeValueAsString(options))));
    }

    @Test
    void parameters_strictDeclarationWholeOverrideAndDeepSnapshot() throws Exception {
        for (var kind : Kind.values()) {
            var value = options(kind, "g", "V");
            var content = content(kind, value);
            QueryAssets.validate(content, json);
            var resolved = QueryAssets.resolve(content, Map.of("input", value), json, false);
            value.put("mappingVersion", 2L);
            assertEquals(1L, ((Map<?, ?>) resolved.get("input")).get("mappingVersion"));
            var originalItems = (List<?>) value.get(kind == Kind.CYCLE ? "vertices" : "pairs");
            @SuppressWarnings("unchecked")
            var originalEndpoint = (Map<String, Object>) (kind == Kind.CYCLE ? originalItems.getFirst()
                    : ((Map<?, ?>) originalItems.getFirst()).get("left"));
            String originalId = (String) originalEndpoint.get("elementId");
            originalEndpoint.put("elementId", "changed-after-resolve");
            var snapshot = (Map<?, ?>) resolved.get("input");
            var snapshotItems = (List<?>) snapshot.get(kind == Kind.CYCLE ? "vertices" : "pairs");
            var endpointSnapshot = (Map<?, ?>) (kind == Kind.CYCLE ? snapshotItems.getFirst()
                    : ((Map<?, ?>) snapshotItems.getFirst()).get("left"));
            assertEquals(originalId, endpointSnapshot.get("elementId"));
            assertThrows(UnsupportedOperationException.class, endpointSnapshot::clear);
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.resolve(content,
                    Map.of("input", Map.of("mappingVersion", 1)), json, false));
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(new QueryAssets.Content("x", null,
                    "MATCH (v:V) RETURN v", content.parameters()), json));
            var wrong = content(kind == Kind.JACCARD ? Kind.CYCLE : Kind.JACCARD,
                    options(kind == Kind.JACCARD ? Kind.CYCLE : Kind.JACCARD, "g", "V"));
            assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(new QueryAssets.Content("x", null,
                    wrong.cypher(), content.parameters()), json));
            for (var parameter : List.of(new QueryAssets.Parameter(content.parameters().get("input").type(), true, null),
                    new QueryAssets.Parameter(content.parameters().get("input").type(), false, json.writeValueAsString(value))))
                assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(new QueryAssets.Content("x", null,
                        content.cypher(), Map.of("input", parameter)), json));
        }
    }

    @Test
    void cards_matchingProcedureAndTypeAreRequired() throws Exception {
        for (var kind : Kind.values()) {
            var value = options(kind, "g", "V");
            var content = content(kind, value);
            String parameters = json.writeValueAsString(Map.of("input", value));
            var good = new WorkbenchDocuments.Card("a", "分析", "g", content.cypher(), parameters, "table", 12, 320);
            WorkbenchDocuments.validate(new WorkbenchDocuments.Dashboard("看板", List.of(good)), json);
            var bad = new WorkbenchDocuments.Card("a", "分析", "g", "CALL algo.reachability($input)", parameters, "table", 12, 320);
            assertThrows(IllegalArgumentException.class, () -> WorkbenchDocuments.validate(new WorkbenchDocuments.Dashboard("看板", List.of(bad)), json));
        }
    }

    @Test
    void snapshot_assetsAndStandaloneCardsRequireExplicitCompatibleReaderAndSurviveRestart() throws Exception {
        for (var kind : Kind.values()) {
            var fixture = MetadataMigrationTest.fixture(root.resolve(kind.name()));
            var schema = new MappingStore(fixture.state(), json).current(MetadataMigrationTest.GRAPH).schema();
            var content = content(kind, options(kind, MetadataMigrationTest.GRAPH, "V"));
            String id = UUID.randomUUID().toString();
            new WorkbenchStore(fixture.state(), json).query(MetadataMigrationTest.GRAPH, id, 0, content,
                    new QueryAssets.Validation(1, schema, Map.of()));
            assertEquals(content, new WorkbenchStore(fixture.state(), json).query(MetadataMigrationTest.GRAPH, id, 1).content());
            MetadataMaintenance.freezeFile(fixture.state(), MetadataMigrationTest.TOKEN);
            var floor = FileReaderFloor.enable(fixture.state(), MetadataMigrationTest.TOKEN, LocalAnalysisAssets.CAPABILITY);
            assertEquals(List.of(LocalAnalysisAssets.CAPABILITY), floor.floor().requiredCapabilities());
            Path bundle = root.resolve(kind.name() + "-bundle"), restored = root.resolve(kind.name() + "-restored");
            MetadataSnapshots.exportFile(fixture.state(), bundle, MetadataMigrationTest.TOKEN);
            var review = MetadataSnapshots.reviewImport(bundle);
            assertEquals(List.of(LocalAnalysisAssets.CAPABILITY, SourceRef.CAPABILITY), review.requiredCapabilities());
            assertThrows(IOException.class, () -> MetadataSnapshots.importFile(bundle, restored, MetadataMigrationTest.TOKEN));
            MetadataSnapshots.importFile(bundle, restored, MetadataMigrationTest.TOKEN,
                    new MetadataSnapshots.ImportApproval(review.snapshot().digest(), Set.of(LocalAnalysisAssets.CAPABILITY, SourceRef.CAPABILITY)));
            assertEquals(content, new WorkbenchStore(restored, json).query(MetadataMigrationTest.GRAPH, id, 1).content());

            var cardFixture = MetadataMigrationTest.fixture(root.resolve(kind.name() + "-cards"));
            var card = new WorkbenchDocuments.Card("a", "分析", MetadataMigrationTest.GRAPH, content.cypher(),
                    json.writeValueAsString(Map.of("input", options(kind, MetadataMigrationTest.GRAPH, "V"))), "table", 12, 320);
            new WorkbenchStore(cardFixture.state(), json).board(MetadataMigrationTest.GRAPH, "default", 0,
                    new WorkbenchDocuments.Dashboard("分析", List.of(card)));
            MetadataMaintenance.freezeFile(cardFixture.state(), MetadataMigrationTest.TOKEN);
            Path cardBundle = root.resolve(kind.name() + "-card-bundle");
            MetadataSnapshots.exportFile(cardFixture.state(), cardBundle, MetadataMigrationTest.TOKEN);
            assertEquals(List.of(LocalAnalysisAssets.CAPABILITY, SourceRef.CAPABILITY), MetadataSnapshots.reviewImport(cardBundle).requiredCapabilities());
        }
    }
}
