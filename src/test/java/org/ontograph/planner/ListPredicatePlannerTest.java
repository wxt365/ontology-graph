package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 从公开编译入口约束量词装配边界；三值语义另由实库独立预期验证。
 */
class ListPredicatePlannerTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private VariablePath compile(Schema schema, String query, Map<String, Object> arguments) {
        return (VariablePath) Compiler.compile(schema, query, arguments, 501).execution();
    }

    @Test
    void compile_generatedTables_avoidCaseInsensitiveMappingCollisionsAndReuseMembers() throws Exception {
        var original = schema();
        var vertices = new LinkedHashMap<>(original.vertices());
        for (String table : List.of("__ONTOGRAPH_MATCHES", "__ONTOGRAPH_MATCHES__LIST_0",
                "__ONTOGRAPH_MATCHES__LIST_0_", "__ONTOGRAPH_MATCHES__RULE_0", "__ONTOGRAPH_MATCHES__RULE_0_"))
            vertices.put("unused" + vertices.size(), GraphFixtures.mapping(table, "id", null, null, null, null, Map.of()));
        var plan = compile(new Schema(vertices, original.edges()),
                "MATCH (a:person)-[r:knows*0..1]->(b:person) WHERE ALL(x IN r WHERE x.weight>0) "
                        + "AND ANY(y IN r WHERE y.weight<2) RETURN count(a)", Map.of());
        assertEquals("__ontograph_matches_", plan.matchTable());
        assertEquals("__ontograph_matches__list_0__", plan.listRules().getFirst().membershipTable());
        assertEquals("__ontograph_matches__rule_0__", plan.listRules().getFirst().resultTable());
        assertEquals("__ontograph_matches__rule_1", plan.listRules().getLast().resultTable());
        assertEquals(plan.listRules().getFirst().membershipTable(), plan.listRules().getLast().membershipTable());
        assertTrue(plan.result().sql().contains("`__ontograph_matches__rule_0__` q0 ON q0.match_id=m.match_id"));
    }

    @Test
    void compile_multiplePaths_keepMembershipCorrelationAndListKindsSeparate() throws Exception {
        var plan = compile(schema(), "MATCH p=(a:person)-[r:knows*0..1]->(b:person), "
                + "q=(c:person)-[s:knows*0..1]->(d:person) WHERE ALL(x IN nodes(p) WHERE x.age>0) "
                + "AND ANY(x IN nodes(q) WHERE x.age>0) AND NONE(x IN r WHERE x.weight>0) "
                + "AND SINGLE(x IN s WHERE x.weight>0) AND ALL(y IN nodes(p) WHERE y.age<100) RETURN count(p)", Map.of());
        var rules = plan.listRules();
        assertEquals(4, rules.stream().map(VariablePath.ListRule::membershipTable).distinct().count());
        assertEquals(rules.get(0).membershipTable(), rules.get(4).membershipTable());
        assertTrue(rules.get(0).source().vertices());
        assertEquals(VariablePath.ValueKind.PATH, rules.get(1).source().kind());
        assertEquals(VariablePath.ValueKind.EDGES, rules.get(2).source().kind());
        for (int index = 0; index < 4; index++)
            assertTrue(rules.get(index).evaluation().sql().contains("i" + index + ".list_id=m."
                    + List.of("path_id", "path_id_1", "trail_0", "trail_1").get(index)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compile_quantifiersAndFinalWhere_shareExact4096ValueBoundary(boolean finalWhereFirst) throws Exception {
        String rules = String.join(" AND ", Collections.nCopies(4, "ANY(x IN r WHERE x.weight IN $values)"));
        String where = finalWhereFirst ? "a.age IN $tail AND " + rules : rules + " AND a.age IN $tail";
        String query = "MATCH (a:person)-[r:knows*0]->(b:person) WHERE " + where + " RETURN count(a)";
        var plan = compile(schema(), query, Map.of("values", Collections.nCopies(1000, 1), "tail", Collections.nCopies(96, 2)));
        assertEquals(4000, plan.listRules().stream().mapToInt(rule -> rule.evaluation().parameters().size()).sum());
        assertEquals(Collections.nCopies(96, 2), plan.result().parameters());
        var failure = assertThrows(IllegalArgumentException.class, () -> compile(schema(), query,
                Map.of("values", Collections.nCopies(1000, 1), "tail", Collections.nCopies(97, 2))));
        assertEquals("查询绑定值最多允许 4096 个", failure.getMessage());
    }

    @Test
    void compile_maximumRuleCount_preservesAliasesAndSharedMembership() throws Exception {
        var plan = compile(schema(), "MATCH (a:person)-[r:knows*0]->(b:person) WHERE "
                + String.join(" AND ", Collections.nCopies(32, "ALL(x IN r WHERE true)")) + " RETURN count(a)", Map.of());
        assertEquals(32, plan.listRules().size());
        assertEquals(1, plan.listRules().stream().map(VariablePath.ListRule::membershipTable).distinct().count());
        assertTrue(plan.result().sql().contains("q31.value"));
        assertTrue(plan.listRules().getLast().evaluation().sql().contains("l31.mapped_label"));
    }

    @Test
    void compile_nestedRule_keepsScopeErrorAheadOfNonListSource() throws Exception {
        var failure = assertThrows(IllegalArgumentException.class, () -> compile(schema(),
                "MATCH (a:person)-[r:knows*0]->(b:person) WHERE ALL(x IN r WHERE ANY(y IN a WHERE true)) RETURN a", Map.of()));
        assertEquals("当前不支持嵌套列表量词", failure.getMessage());
    }

    @Test
    void compile_unknownSource_keepsVisibilityErrorAheadOfNestedRule() throws Exception {
        var failure = assertThrows(IllegalArgumentException.class, () -> compile(schema(),
                "MATCH (a:person)-[r:knows*0]->(b:person) WHERE ALL(x IN r WHERE ANY(y IN missing WHERE true)) RETURN a", Map.of()));
        assertEquals("列表引用了尚未定义的变量 missing", failure.getMessage());
    }
}
