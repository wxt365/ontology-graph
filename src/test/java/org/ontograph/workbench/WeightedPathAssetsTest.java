package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.nio.file.Path;
import java.io.IOException;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.storage.*;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class WeightedPathAssetsTest {
    private static final Map<String, Object> OPTIONS = Map.of(
            "mappingVersion", 1L,
            "source", Map.of("elementId", "g/v:person:MQ"),
            "target", Map.of("elementId", "g/v:person:Mw"),
            "relationshipType", "links", "direction", "OUT", "weightProperty", "cost");

    @Test
    void validateAndSnapshot_preserveDedicatedType() {
        var value = WeightedPathAssets.validateValue(OPTIONS);
        assertEquals("links", value.relationshipType());
        assertEquals(OPTIONS, WeightedPathAssets.snapshot(OPTIONS));
    }

    @Test
    void declaration_rejectsWeightedOptionsOnOtherProcedure() {
        var content = new QueryAssets.Content("weighted", null, "CALL algo.reachability($options)",
                Map.of("options", new QueryAssets.Parameter(QueryAssets.Type.WEIGHTED_PATH_OPTIONS, true, "{}")));
        assertThrows(IllegalArgumentException.class, () -> QueryAssets.validate(content,
                new com.fasterxml.jackson.databind.ObjectMapper()));
    }

    record Snapshot(Path bundle, String id, QueryAssets.Content content) {}

    static Snapshot exportWeightedSnapshot(Path root) throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("source"));
        String graph = MetadataMigrationTest.GRAPH;
        var json = new ObjectMapper();
        var schema = new MappingStore(fixture.state(), json).current(graph).schema();
        String id = UUID.randomUUID().toString();
        var content = new QueryAssets.Content("最低成本", null, "CALL algo.weightedShortestPath($options)",
                Map.of("options", new QueryAssets.Parameter(QueryAssets.Type.WEIGHTED_PATH_OPTIONS,
                        true, json.writeValueAsString(OPTIONS))));
        new WorkbenchStore(fixture.state(), json).query(graph, id, 0, content, new QueryAssets.Validation(1, schema, Map.of()));
        String token = MetadataMigrationTest.TOKEN;
        MetadataMaintenance.freezeFile(fixture.state(), token);
        FileReaderFloor.enable(fixture.state(), token, WeightedPathAssets.CAPABILITY);
        Path bundle = root.resolve("bundle");
        MetadataSnapshots.exportFile(fixture.state(), bundle, token);
        return new Snapshot(bundle, id, content);
    }

    @Test
    void restoreRequiresExplicitReaderApproval(@TempDir Path root) throws Exception {
        var snapshot = exportWeightedSnapshot(root);
        Path bundle = snapshot.bundle(), restored = root.resolve("restored");
        String token = MetadataMigrationTest.TOKEN;
        var review = MetadataSnapshots.reviewImport(bundle);
        assertEquals(List.of(SourceRef.CAPABILITY, WeightedPathAssets.CAPABILITY), review.requiredCapabilities());
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(bundle, restored, token));
        MetadataSnapshots.importFile(bundle, restored, token,
                new MetadataSnapshots.ImportApproval(review.snapshot().digest(), Set.of(SourceRef.CAPABILITY, WeightedPathAssets.CAPABILITY)));
        assertEquals(snapshot.content(), new WorkbenchStore(restored, new ObjectMapper())
                .query(MetadataMigrationTest.GRAPH, snapshot.id(), 1).content());
    }
}
