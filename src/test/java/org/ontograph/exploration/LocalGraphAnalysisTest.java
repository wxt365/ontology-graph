package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.analysis.AnalysisScope;
import org.ontograph.executor.analysis.LocalAnalysisLimits;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.LocalGraphProcedures;
import org.ontograph.planner.LocalGraphProcedures.Kind;

import static org.junit.jupiter.api.Assertions.*;

class LocalGraphAnalysisTest {
    private final Schema schema = new Schema(Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of()),
            "S", GraphFixtures.mapping("software", "id", null, null, null, null, Map.of())),
            Map.of("R", GraphFixtures.mapping("links", "id", "P", "P", "src", "dst", Map.of()),
                    "S", GraphFixtures.mapping("uses", "id", "P", "S", "src", "dst", Map.of())));
    private final Map<String, Map<String, String>> columns = Map.of("internal.graph_demo.people", Map.of("id", "varchar(32)"),
            "internal.graph_demo.software", Map.of("id", "varchar(32)"));

    private AnalysisScope scope(LocalAnalysisLimits limits) {
        return new AnalysisScope(new QueryCancellation(), System.nanoTime() + 10_000_000_000L, limits);
    }
    private Map<String, Object> endpoint(String value) {
        return Map.of("elementId", ElementLookup.scope("g") + GraphValue.elementId(false, "P", value));
    }
    private LocalGraphProcedures.Options options(Kind kind) {
        var input = new LinkedHashMap<String, Object>(Map.of("mappingVersion", 1, "relationshipTypes", List.of("R", "S")));
        if (kind == Kind.CYCLE) input.put("vertices", List.of(endpoint("a"), endpoint("b")));
        else {
            input.put("direction", "OUT"); input.put("pairs", List.of(Map.of("left", endpoint("a"), "right", endpoint("b"))));
        }
        return LocalGraphProcedures.options(kind, input, Query.ExecutionLimits.DEFAULT);
    }
    private boolean seeds(org.ontograph.planner.Compiler.Plan plan) { return plan.shape().columns().size() == 1; }
    private List<List<Object>> run(Kind kind, AnalysisScope scope, GraphElements.Runner runner, Query.ExecutionLimits bytes) throws Exception {
        var request = LocalGraphAnalysis.prepare("g", schema, options(kind), scope);
        return LocalGraphAnalysis.read(request, columns, runner, bytes, scope);
    }

    @Test
    void read_totalNeighborsAcrossIdentityDomainsAndEdges_failWithoutPartialSuccess() throws Exception {
        var limits = new LocalAnalysisLimits(128, 512, 1, 1, 10000);
        assertThrows(Query.TraversalLimit.class, () -> run(Kind.JACCARD, scope(limits),
                plan -> plan.sql().startsWith("WITH") ? List.of(List.of(1L, 1L, 1L)) : List.of(List.of("a"), List.of("b")), Query.ExecutionLimits.DEFAULT));
        assertThrows(Query.TraversalLimit.class, () -> run(Kind.CYCLE, scope(limits),
                plan -> seeds(plan) ? List.of(List.of("a"), List.of("b"))
                        : List.of(List.of("e1", "a", "b"), List.of("e2", "b", "a")), Query.ExecutionLimits.DEFAULT));
        assertThrows(Query.ResultLimit.class, () -> run(Kind.CYCLE, scope(LocalAnalysisLimits.DEFAULT),
                plan -> List.of(), new Query.ExecutionLimits(30, 16, 64)));
        assertThrows(Query.TraversalLimit.class, () -> LocalGraphAnalysis.prepare("g", schema, options(Kind.JACCARD),
                scope(new LocalAnalysisLimits(1, 1, 10, 10, 10000))));
    }

    @Test
    void read_missingOrConflictingIdentityAndCancellation_failAndAllowFreshRequest() throws Exception {
        assertThrows(ElementLookup.NotFound.class, () -> run(Kind.CYCLE, scope(LocalAnalysisLimits.DEFAULT),
                plan -> List.of(), Query.ExecutionLimits.DEFAULT));
        assertThrows(java.sql.SQLException.class, () -> run(Kind.CYCLE, scope(LocalAnalysisLimits.DEFAULT),
                plan -> seeds(plan) ? List.of(List.of("a"), List.of("b"))
                        : List.of(List.of("e1", "a", "b"), List.of("e1", "b", "a")), Query.ExecutionLimits.DEFAULT));
        var scope = scope(LocalAnalysisLimits.DEFAULT);
        assertThrows(QueryCancellation.Cancelled.class, () -> run(Kind.CYCLE, scope, plan -> {
            scope.cancellation().cancel(); return List.of(List.of("a"));
        }, Query.ExecutionLimits.DEFAULT));
        var rows = run(Kind.CYCLE, scope(LocalAnalysisLimits.DEFAULT),
                plan -> seeds(plan) ? List.of(List.of("a"), List.of("b")) : List.of(), Query.ExecutionLimits.DEFAULT);
        assertEquals(false, rows.getFirst().getFirst());
        assertEquals(2, ((List<?>) rows.getFirst().get(2)).size());
    }
}
