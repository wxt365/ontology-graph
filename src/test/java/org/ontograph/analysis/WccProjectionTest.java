package org.ontograph.analysis;

import org.ontograph.GraphFixtures;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class WccProjectionTest {
    @Test
    void projection_strictJsonAndIdentityScopeKeepOnlySelectedBindings() throws Exception {
        var json = Schema.strictMapper(new ObjectMapper());
        String input = "{\"mappingVersion\":9007199254740993,\"vertexLabels\":[\"C\"],\"relationshipTypes\":[\"R\"]}";
        var projection = json.readValue(input, WccProjection.class);
        assertEquals(9007199254740993L, projection.mappingVersion());
        for (String invalid : List.of(input.replace("9007199254740993", "1.5"), input.replace("9007199254740993", "\"1\""),
                input.replace("9007199254740993", "0"), input.replace("[\"C\"]", "[]"), input.replace("[\"R\"]", "[\"R\",\"R\"]"),
                input.replace("[\"R\"]", "null"), input.replace("}", ",\"unknown\":1}")))
            assertThrows(Exception.class, () -> json.readValue(invalid, WccProjection.class));
        var primary = GraphFixtures.mapping("people", "id", null, null, null, null, Map.of("name", "name"));
        var schema = new Schema(Map.of("P", primary, "C", GraphFixtures.mapping("members", "id", null, null, null, null, Map.of()), "Other", primary),
                Map.of("R", GraphFixtures.mapping("links", "id", "C", "P", "src", "dst", Map.of("cost", "cost"))), Map.of("C", "P"));
        var selected = projection.bindings(schema);
        var isolated = new WccProjection(1, List.of("P"), List.of(), null).bindings(schema);
        assertTrue(isolated.edges().isEmpty());
        assertEquals(Set.of("P"), isolated.vertices().keySet());
        assertEquals(Set.of("P", "C"), selected.vertices().keySet());
        assertTrue(selected.vertices().values().stream().allMatch(value -> value.properties().isEmpty()));
        assertTrue(selected.edges().get("R").properties().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new WccProjection(1, List.of("Other"), List.of("R"), null).bindings(schema));
        assertThrows(IllegalArgumentException.class, () -> new WccProjection(1, List.of("P"), List.of("missing"), null).bindings(schema));
        assertThrows(IllegalArgumentException.class, () -> new WccProjection(1, Collections.nCopies(33, "P"), List.of("R"), null));
    }
}
