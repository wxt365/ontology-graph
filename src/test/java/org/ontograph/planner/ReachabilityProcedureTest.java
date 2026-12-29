package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.math.BigDecimal;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherSyntax;

import static org.junit.jupiter.api.Assertions.*;

class ReachabilityProcedureTest {
    private Map<String, Object> options() {
        return new LinkedHashMap<>(Map.of("mappingVersion", 1L, "sources", List.of(Map.of("elementId", "identity")),
                "direction", "OUT", "maxHops", 3));
    }

    private ReachabilityProcedure.Options parse(Map<String, Object> options) {
        return ReachabilityProcedure.parse(CypherSyntax.procedure("CALL algo.reachability($options)"),
                Map.of("options", options), ReachabilityLimits.DEFAULT, 1000, Query.ExecutionLimits.DEFAULT);
    }

    @Test
    void parse_validRequest_snapshotsOptionsAndAcceptsCaseInsensitiveProcedure() {
        var options = options();
        var sources = new ArrayList<>(List.of(Map.of("elementId", "a", "label", "P")));
        options.put("sources", sources);
        var parsed = parse(options);
        sources.clear();
        assertEquals(1, parsed.sources().size());
        assertEquals("P", parsed.sources().getFirst().label());
        assertEquals(List.of(), parsed.relationshipTypes());
        assertNotNull(ReachabilityProcedure.parse(CypherSyntax.procedure(" \n cAlL ALGO.Reachability($args);"),
                Map.of("args", options()), ReachabilityLimits.DEFAULT, 1000, Query.ExecutionLimits.DEFAULT));
        assertNull(CypherSyntax.procedure("MATCH (n) RETURN n"));
    }

    @Test
    void parse_invalidFieldsTypesAndRanges_rejectsWithoutCoercion() {
        var bad = new ArrayList<Map<String, Object>>();
        for (String field : List.of("mappingVersion", "sources", "direction", "maxHops")) {
            var value = options(); value.remove(field); bad.add(value);
            value = options(); value.put(field, null); bad.add(value);
        }
        for (Object version : List.of(0, -1, "1", new BigDecimal("1"), Double.NaN)) {
            var value = options(); value.put("mappingVersion", version); bad.add(value);
        }
        for (Object hops : List.of(-1, 2147483648L, 1.0, "1")) {
            var value = options(); value.put("maxHops", hops); bad.add(value);
        }
        for (Object direction : List.of("out", 0, "SIDE")) {
            var value = options(); value.put("direction", direction); bad.add(value);
        }
        for (Object sources : List.of(List.of(), List.of("a"), List.of(Map.of("elementId", " ")),
                List.of(Map.of("elementId", "a", "extra", 1)), List.of(Map.of("elementId", "a", "label", "")))) {
            var value = options(); value.put("sources", sources); bad.add(value);
        }
        for (Object types : List.of("R", List.of("R", "R"), List.of(1), List.of(" "))) {
            var value = options(); value.put("relationshipTypes", types); bad.add(value);
        }
        var unknown = options(); unknown.put("extra", 1); bad.add(unknown);
        for (var value : bad) assertThrows(IllegalArgumentException.class, () -> parse(value), value.toString());
    }

    @Test
    void parse_duplicatesAndByteBudget_cannotBypassInputLimits() {
        var options = options();
        options.put("sources", Collections.nCopies(129, Map.of("elementId", "a")));
        assertThrows(IllegalArgumentException.class, () -> parse(options));
        options.put("sources", List.of(Map.of("elementId", "a"), Map.of("elementId", "a")));
        var call = CypherSyntax.procedure("CALL algo.reachability($options)");
        assertThrows(IllegalArgumentException.class, () -> ReachabilityProcedure.parse(call, Map.of("options", options),
                ReachabilityLimits.DEFAULT, 1, Query.ExecutionLimits.DEFAULT));
        assertThrows(Query.ResultLimit.class, () -> ReachabilityProcedure.parse(call, Map.of("options", options()),
                ReachabilityLimits.DEFAULT, 1000, new Query.ExecutionLimits(30, 4, 4)));
        assertThrows(IllegalArgumentException.class, () -> ReachabilityProcedure.parse(call,
                Map.of("options", options(), "unused", 1), ReachabilityLimits.DEFAULT, 1000, Query.ExecutionLimits.DEFAULT));
    }

    @Test
    void syntax_composedCallsAndUnknownProcedures_areRejectedAndMatchContractStaysStrict() {
        for (String cypher : List.of("CALL algo.reachability({})", "CALL algo.reachability($o,$x)",
                "CALL algo.reachability($o) YIELD elementId", "CALL algo.reachability($o) RETURN elementId",
                "CALL algo.reachability($o); MATCH (n) RETURN n", "CALL algo.reachability($o) LIMIT 1"))
            assertThrows(IllegalArgumentException.class, () -> CypherSyntax.procedure(cypher), cypher);
        assertThrows(IllegalArgumentException.class, () -> ReachabilityProcedure.parse(CypherSyntax.procedure("CALL algo.other($o)"),
                Map.of("o", options()), ReachabilityLimits.DEFAULT, 1000, Query.ExecutionLimits.DEFAULT));
        var schema = new Schema(Map.of("N", GraphFixtures.mapping("nodes", "id", null, null, null, null, Map.of())), Map.of());
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, "MATCH (n:N) RETURN n", Map.of("o", options()), 10));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema, "CALL algo.reachability($o)", Map.of("o", 1), 10));
    }

    @Test
    void limits_invalidConfiguration_failsAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(0, 1, 1, 1, 100));
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(1001, 1, 1, 1, 100));
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(1, 0, 1, 1, 100));
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(1, 1, 1000001, 1, 100));
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(1, 1, 1, 513, 100));
        assertThrows(IllegalArgumentException.class, () -> new ReachabilityLimits(1, 1, 1, 1, 99));
        assertEquals(128, ReachabilityLimits.DEFAULT.maxSources());
    }
}
