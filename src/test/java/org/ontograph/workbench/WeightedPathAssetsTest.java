package org.ontograph.workbench;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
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
}
