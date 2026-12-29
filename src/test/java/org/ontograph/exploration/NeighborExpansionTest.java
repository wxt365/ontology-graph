package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.metadata.Schema;
import org.ontograph.executor.sql.Query;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class NeighborExpansionTest {
    @Test void read_explicitByteBudget_rejectsOversizedVertexBeforeReadingNeighbors() throws Exception {
        var expansion = new NeighborExpansion();
        var request = expansion.prepare("example", 1, schema(), id(1), null,
                NeighborExpansion.Direction.OUT, List.of("R"), 1, null);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var error = assertThrows(Query.ResultLimit.class, () -> expansion.read(request,
                Map.of("internal.graph_demo.people", Map.of("id", "int"), "internal.graph_demo.rel", Map.of("id", "int")), plan -> {
                    calls.incrementAndGet();
                    return List.of(List.of(vertex(1)));
                }, new Query.ResultBudget(new Query.ExecutionLimits(30, 8, 64))));
        assertEquals(8, error.limit().maximum());
        assertEquals(1, calls.get());
    }

    Schema schema() {
        return new Schema(Map.of("P", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of())),
                Map.of("R", GraphFixtures.mapping("rel", "id", "P", "P", "src", "dst", Map.of())));
    }

    String id(long value) {
        return ElementLookup.scope("example") + GraphValue.elementId(false, "P", value);
    }

    GraphValue.Vertex vertex(long value) {
        return new GraphValue.Vertex(GraphValue.elementId(false, "P", value), Long.toString(value), List.of("P"), Map.of());
    }

    @Test
    void cursor_boundToEveryConditionAndInstance_rejectsTamperingAndAliases() throws Exception {
        var expansion = new NeighborExpansion();
        var schema = schema();
        var request = expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, null);
        var page = expansion.read(request, Map.of("internal.graph_demo.people", Map.of("id", "int"), "internal.graph_demo.rel", Map.of("id", "int")), plan -> {
            if (plan.sql().contains("FROM `internal`.`graph_demo`.`rel` e")) {
                var rows = new ArrayList<List<Object>>();
                for (long n : List.of(1L, 2L))
                    rows.add(List.of(n, 1L, 2L,
                            new GraphValue.Edge(GraphValue.elementId(true, "R", n), Long.toString(n), "R", vertex(1).elementId(), vertex(2).elementId(), Map.of())));
                return rows;
            }
            return List.of(List.of(vertex(Long.parseLong(plan.parameters().getFirst().toString()))));
        });
        assertEquals(1, page.edges());
        assertEquals(1, page.neighbors());
        assertNotNull(page.nextCursor());
        assertNotNull(expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, page.nextCursor()));
        assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema, id(2), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, page.nextCursor()));
        assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 2, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, page.nextCursor()));
        assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.BOTH, List.of("R"), 1, page.nextCursor()));
        assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of(), 1, page.nextCursor()));
        assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 2, page.nextCursor()));
        for (String token : List.of("!" + page.nextCursor(), page.nextCursor() + "=", "", "x".repeat(700001)))
            assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, token));
        assertThrows(IllegalArgumentException.class, () -> new NeighborExpansion().prepare("example", 1, schema, id(1), null, NeighborExpansion.Direction.OUT, List.of("R"), 1, page.nextCursor()));
    }

    @Test
    void prepare_invalidFiltersAndBudgets_failBeforeDatabase() {
        var expansion = new NeighborExpansion();
        for (var types : List.of(List.of("missing"), List.of("R", "R"), Collections.nCopies(129, "R")))
            assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema(), id(1), null, NeighborExpansion.Direction.OUT, types, 1, null));
        for (int limit : List.of(0, 101))
            assertThrows(IllegalArgumentException.class, () -> expansion.prepare("example", 1, schema(), id(1), null, NeighborExpansion.Direction.OUT, null, limit, null));
    }

    @Test
    void plan_nativeCompositeKeysetAndOrDirections_preservesBindingsAndFiltersDanglingEndpoints() throws Exception {
        var edges = Map.of("R", GraphFixtures.mapping("rel", null, "P", "P", "src", "dst", Map.of(), List.of("site", "id"), null, null));
        var schema = new Schema(schema().vertices(), edges);
        var plan = NeighborExpansion.plan(schema, "R", "P", 7L, NeighborExpansion.Direction.BOTH, new GraphKey.Tuple(List.of("图", 10L)), 3);
        assertTrue(plan.sql().contains("e.`src` = ?") && plan.sql().contains("e.`dst` = ?"));
        assertTrue(plan.sql().contains("e.`site` = ? AND e.`id` > ?"));
        assertTrue(plan.sql().contains("ORDER BY e.`site`,e.`id` LIMIT 3"));
        assertFalse(plan.sql().contains("OFFSET"));
        assertFalse(plan.sql().contains("CAST("));
        assertTrue(plan.sql().contains("EXISTS (SELECT 1 FROM `internal`.`graph_demo`.`people` a"));
        assertEquals(List.of(7L, 7L, "图", "图", 10L), plan.parameters());
    }
}
