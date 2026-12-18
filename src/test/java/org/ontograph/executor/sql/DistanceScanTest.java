package org.ontograph.executor.sql;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.planner.CompositeKeyTest;

import static org.junit.jupiter.api.Assertions.*;

class DistanceScanTest {
    private VariablePath.Relation relation(String label) {
        return new VariablePath.Relation(label, List.of(new VariablePath.Filter("weight", 1)), true);
    }

    @Test
    void group_sameVertexDirections_preservesBothBindingsAndOneSharedRowLimit() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var segment = new VariablePath.Segment("person", "person", List.of(relation("knows")), "BOTH", 0, 5, true);
        var scans = DistanceScan.group(TraversalSql.expansions(schema, segment, "person"));
        assertEquals(1, scans.size());
        var plan = scans.getFirst().neighbors(schema, List.of(1L, 2L), 7);
        assertEquals(List.of(1L, 2L, 1, 1L, 2L, 1), plan.parameters());
        assertTrue(plan.sql().contains(" UNION ALL "));
        assertTrue(plan.sql().contains("WHERE e.`source_id` IN"));
        assertTrue(plan.sql().contains("WHERE e.`target_id` IN"));
        assertTrue(plan.sql().endsWith("adjacency LIMIT 8"), "两个方向共用剩余额度，另读一行判超限");
        assertEquals(List.of(1L, 2L), plan.shape().read(List.of(1L, 2L)));
        assertFalse(plan.sql().contains("MIN_BY("), "纯距离不聚合未使用的单键边标识");
        assertFalse(plan.sql().contains(" AS edge_id"));
    }

    @Test
    void group_crossLabelsAndDifferentFilters_areNeverCoercedIntoOneUnion() {
        var knows = relation("knows");
        var outward = new VariablePath.Expansion("person", "person", knows, false, false);
        var differentLabel = new VariablePath.Expansion("software", "person", knows, true, false);
        var differentRelation = new VariablePath.Expansion("person", "person", relation("other"), true, true);
        var differentFilter = new VariablePath.Expansion("person", "person",
                new VariablePath.Relation("knows", List.of(new VariablePath.Filter("weight", 2)), true), true, true);
        for (var reverse : List.of(differentLabel, differentRelation, differentFilter))
            assertEquals(2, DistanceScan.group(List.of(outward, reverse)).size());
    }

    @Test
    void group_singleDirection_keepsOriginalPlan() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var expansion = new VariablePath.Expansion("person", "software", relation("created"), false, false);
        var expected = TraversalSql.distanceNeighbors(schema, expansion, List.of(1L), 10);
        assertEquals(expected, DistanceScan.group(List.of(expansion)).getFirst().neighbors(schema, List.of(1L), 10));
    }

    @Test
    void group_compositeKeys_preservesLargeIntegersAndAllNativeComponents() throws Exception {
        var schema = new Schema(Map.of("Person", CompositeKeyTest.vertex("people")),
                Map.of("R", CompositeKeyTest.edge("relations", "Person", "Person")));
        var relation = relation("R");
        var scans = DistanceScan.group(List.of(
                new VariablePath.Expansion("Person", "Person", relation, false, false),
                new VariablePath.Expansion("Person", "Person", relation, true, true)));
        var large = new BigInteger("9223372036854775808");
        var key = new GraphKey.Tuple(List.of("图:;", large));
        var plan = scans.getFirst().neighbors(schema, List.of(key), 1);
        assertEquals(List.of("图:;", large, 1, "图:;", large, 1), plan.parameters());
        assertEquals(List.of(key, key), plan.shape().read(List.of("图:;", large, "图:;", large)));
        assertFalse(plan.sql().contains(" AS edge_id"));
        String projection = plan.sql().substring(0, plan.sql().indexOf(" FROM "));
        assertFalse(projection.contains("e.`site`"), "距离前驱选择器不需要边键分量");
        assertTrue(plan.sql().endsWith("adjacency LIMIT 2"));
        var traced = TraversalSql.neighbors(schema,
                new VariablePath.Expansion("Person", "Person", relation, false, false), List.of(key), 1, true);
        assertEquals(List.of(key, key, key), traced.shape().read(
                List.of("图:;", large, "图:;", large, "图:;", large)));
    }
}
