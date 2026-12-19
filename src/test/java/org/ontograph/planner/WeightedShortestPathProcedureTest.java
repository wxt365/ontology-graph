package org.ontograph.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.sql.Query;
import org.ontograph.parser.CypherSyntax;

class WeightedShortestPathProcedureTest {
    private static final Query.ExecutionLimits LIMITS = Query.ExecutionLimits.DEFAULT;

    @Test
    void parse_acceptsFixedOptionsAndPreservesEndpointLabels() {
        var call = CypherSyntax.procedure("CALL algo.weightedShortestPath($options)");
        var options = WeightedShortestPathProcedure.parse(call, Map.of("options", Map.of(
                "mappingVersion", 1L,
                "source", Map.of("elementId", "graph/v:person:MQ", "label", "person"),
                "target", Map.of("elementId", "graph/v:person:Mw"),
                "relationshipType", "knows", "direction", "OUT", "weightProperty", "cost")), 1000, LIMITS);
        assertEquals(1, options.mappingVersion());
        assertEquals("person", options.source().label());
        assertEquals("knows", options.relationshipType());
        assertEquals(WeightedShortestPathProcedure.Direction.OUT, options.direction());
    }

    @Test
    void parse_rejectsUnknownFieldsAndMissingRequiredValues() {
        var call = CypherSyntax.procedure("CALL algo.weightedShortestPath($options)");
        assertThrows(IllegalArgumentException.class, () -> WeightedShortestPathProcedure.parse(call,
                Map.of("options", Map.of("mappingVersion", 1, "source", "x", "target", "y",
                        "relationshipType", "R", "direction", "OUT", "weightProperty", "cost", "extra", 1)), 1000, LIMITS));
        assertThrows(IllegalArgumentException.class, () -> WeightedShortestPathProcedure.parse(call,
                Map.of("options", Map.of("mappingVersion", 1, "source", Map.of("elementId", "x"),
                        "target", Map.of("elementId", "y"), "relationshipType", "R", "direction", "OUT")), 1000, LIMITS));
    }
}
