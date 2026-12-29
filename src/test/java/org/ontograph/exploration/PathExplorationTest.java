package org.ontograph.exploration;

import org.ontograph.GraphFixtures;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class PathExplorationTest {
    Schema schema() {
        var parent = GraphFixtures.mapping("people", null, null, null, null, null, Map.of("name", "name"), List.of("site", "id"), null, null);
        var child = GraphFixtures.mapping("members", null, null, null, null, null, Map.of("display", "name"), parent.idColumns(), null, null);
        var edge = GraphFixtures.mapping("rel", "id", "P", "P", null, null, Map.of(), null, List.of("ss", "si"), List.of("ts", "ti"));
        return new Schema(Map.of("P", parent, "C", child), Map.of("R", edge), Map.of("C", "P"));
    }

    String id(String label, Object key) {
        return ElementLookup.scope("example") + GraphValue.elementId(false, label, key);
    }

    String id() {
        return id("P", new GraphKey.Tuple(List.of("图:;", "170141183460469231731687303715884105727")));
    }

    @Test
    void seed_hiddenCompositeKeysAndParentMembership_areNativeBoundAndLimited() throws Exception {
        var target = ElementLookup.decode("example", schema(), id(), "C");
        var plan = PathExploration.seed(schema(), target, Map.of("internal.graph_demo.members", Map.of("site", "varchar(32)", "id", "largeint")));
        assertTrue(plan.sql().contains("JOIN `internal`.`graph_demo`.`people` p ON v.`site` = p.`site` AND v.`id` = p.`id`"));
        assertTrue(plan.sql().endsWith("LIMIT 2"));
        assertFalse(plan.sql().contains("CAST("));
        assertFalse(plan.sql().contains("图"));
        assertEquals(List.of("图:;", new BigInteger("170141183460469231731687303715884105727")), plan.parameters());
        assertEquals(List.of(new GraphKey.Tuple(List.of("图:;", "170141183460469231731687303715884105727"))), plan.shape().read(List.of("图:;", "170141183460469231731687303715884105727")));
    }

    @Test
    void prepare_invalidKindsFiltersAndRanges_rejectBeforeReadingDoris() {
        for (var types : List.of(List.of("missing"), List.of("R", "R")))
            assertThrows(IllegalArgumentException.class, () -> PathExploration.prepare("example", schema(), id(), null, id(), null, NeighborExpansion.Direction.OUT, types, 1));
        assertThrows(IllegalArgumentException.class, () -> PathExploration.prepare("example", schema(), id(), null, id(), null, NeighborExpansion.Direction.OUT, null, -1));
        assertThrows(IllegalArgumentException.class, () -> PathExploration.prepare("example", schema(), id().replace("v2:", "e2:"), null, id(), null, NeighborExpansion.Direction.OUT, null, 1));
        assertThrows(IllegalArgumentException.class, () -> PathExploration.prepare("example", schema(), id(), null, id("C", new GraphKey.Tuple(List.of("a", 1))), null, NeighborExpansion.Direction.OUT, null, 1));
        var plan = PathExploration.prepare("example", schema(), id(), "C", id(), "P", NeighborExpansion.Direction.BOTH, null, 0);
        assertEquals(List.of("R"), plan.types());
        assertEquals(Map.of("C", "P"), plan.schema().identityLabels());
    }

    @Test
    void read_missingAndDuplicateSeed_areDistinctFromOrdinaryUnreachable() throws Exception {
        var request = PathExploration.prepare("example", schema(), id(), null, id(), null, NeighborExpansion.Direction.OUT, List.of("R"), 0);
        var columns = Map.of("internal.graph_demo.people", Map.of("site", "varchar(32)", "id", "largeint"));
        assertThrows(ElementLookup.NotFound.class, () -> PathExploration.read(request, columns, plan -> List.of(), new QueryCancellation(), ShortestPathLimits.DEFAULT));
        var key = new GraphKey.Tuple(List.of("图:;", "170141183460469231731687303715884105727"));
        assertThrows(SQLException.class, () -> PathExploration.read(request, columns, plan -> List.of(List.of(key), List.of(key)), new QueryCancellation(), ShortestPathLimits.DEFAULT));
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> PathExploration.read(request, columns, plan -> {
            throw new AssertionError("已取消的路径不能执行SQL");
        }, cancellation, ShortestPathLimits.DEFAULT));
    }

    @Test
    void prepare_moreThan32Relationships_rejectsRatherThanSilentlyDroppingTypes() {
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        for (int i = 0; i < 33; i++) edges.put("R" + i, schema().edges().get("R"));
        var large = new Schema(schema().vertices(), edges, schema().identityLabels());
        assertThrows(IllegalArgumentException.class, () -> PathExploration.prepare("example", large, id(), null, id(), null, NeighborExpansion.Direction.BOTH, null, 1));
        assertEquals(1, PathExploration.prepare("example", large, id(), null, id(), null, NeighborExpansion.Direction.BOTH, List.of("R0"), 1).schema().edges().size());
    }
}
