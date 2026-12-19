package org.ontograph.planner;

import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.sql.Query;
import org.ontograph.parser.CypherSyntax;

import static org.junit.jupiter.api.Assertions.*;

class LocalGraphProceduresTest {
    @Test
    void parse_strictKindsAndParameters_rejectUnknownMissingNullAndNonIntegerVersion() {
        var endpoint = Map.of("elementId", "id");
        var value = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "direction", "OUT",
                "relationshipTypes", List.of("R"), "pairs", List.of(Map.of("left", endpoint, "right", endpoint))));
        var call = CypherSyntax.procedure("CALL algo.jaccard($x)");
        assertEquals(LocalGraphProcedures.Kind.JACCARD, LocalGraphProcedures.parse(call, Map.of("x", value), Query.ExecutionLimits.DEFAULT).kind());
        assertThrows(IllegalArgumentException.class, () -> LocalGraphProcedures.parse(call, Map.of("options", value), Query.ExecutionLimits.DEFAULT));
        for (Object bad : Arrays.asList(null, 1.1, -1, "1")) {
            var copy = new LinkedHashMap<>(value); copy.put("mappingVersion", bad);
            assertThrows(IllegalArgumentException.class, () -> LocalGraphProcedures.options(LocalGraphProcedures.Kind.JACCARD, copy, Query.ExecutionLimits.DEFAULT));
        }
        for (String name : List.of("pairs", "mappingVersion", "direction", "relationshipTypes")) {
            var copy = new LinkedHashMap<>(value); copy.remove(name);
            assertThrows(IllegalArgumentException.class, () -> LocalGraphProcedures.options(LocalGraphProcedures.Kind.JACCARD, copy, Query.ExecutionLimits.DEFAULT));
        }
        value.put("extra", true);
        assertThrows(IllegalArgumentException.class, () -> LocalGraphProcedures.options(LocalGraphProcedures.Kind.JACCARD, value, Query.ExecutionLimits.DEFAULT));
        assertNull(LocalGraphProcedures.kind(CypherSyntax.procedure("CALL algo.unknown($options)")));
    }
}
