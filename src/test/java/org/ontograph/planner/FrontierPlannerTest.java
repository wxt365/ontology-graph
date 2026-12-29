package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherSyntax;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 种子剪枝不能改变匹配集合；分段和量词/最终条件必须共同遵守输入预算。
 */
class FrontierPlannerTest {
    private static final TraversalLimits LIMITS = new TraversalLimits(3, 7, 5000, 20000, 1000, 128, 5000);

    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private VariablePath compile(Schema schema, String text, Map<String, Object> arguments) {
        return assertInstanceOf(VariablePath.class, Compiler.compile(schema, text, arguments, 501, LIMITS).execution());
    }

    @Test
    void compile_seedConjunction_preservesNegationAndExcludesCrossEndpointPathAndListPredicates() throws Exception {
        var age = new BigDecimal("18.50");
        var upper = new BigInteger("9007199254740993");
        var plan = compile(schema(), "MATCH p=(a:person {name:$name})-[r:knows*0..2]->(b:person) "
                        + "WHERE NOT (a.age<$age OR a.age IN $ages) AND a.age<b.age "
                        + "AND (a.name=$other OR b.age>$minimum) AND length(p)>=$hops "
                        + "AND ALL(e IN r WHERE e.weight>$weight) RETURN count(p)",
                Map.of("name", "marko", "age", age, "ages", List.of(21L, upper), "other", "peter", "minimum", 20,
                        "hops", 0, "weight", 0.4));
        assertEquals(List.of("marko", age, 21L, upper), plan.seeds().parameters());
        assertSame(age, plan.seeds().parameters().get(1));
        assertSame(upper, plan.seeds().parameters().get(3));
        assertTrue(plan.seeds().sql().contains("NOT ("));
        assertTrue(plan.seeds().sql().contains("s.`p_age` < ? OR s.`p_age` IN (?,?)"));
        assertTrue(plan.seeds().sql().endsWith(" LIMIT 8"));
        assertEquals(List.of("marko", age, 21L, upper, "peter", 20, 0), plan.result().parameters());
        assertEquals(List.of(0.4), plan.listRules().getFirst().evaluation().parameters());
        assertSame(LIMITS, plan.limits());
    }

    static Stream<Arguments> seedAlternatives() {
        return Stream.of(
                Arguments.of("a.age>$low OR a.age<$high", List.of(18, 30)),
                Arguments.of("a.age>$low OR b.age<$high", List.of()),
                Arguments.of("NOT (a.age>$low OR b.age<$high)", List.of()));
    }

    @ParameterizedTest
    @MethodSource("seedAlternatives")
    void compile_orAndNot_pushOnlyWholeRootDependentExpressions(String where, List<Object> expected) throws Exception {
        var plan = compile(schema(), "MATCH (a:person)-[:knows*0..1]->(b:person) WHERE " + where + " RETURN count(*)",
                Map.of("low", 18, "high", 30));
        assertEquals(expected, plan.seeds().parameters());
        assertEquals(List.of(18, 30), plan.result().parameters());
        if (expected.isEmpty()) assertFalse(plan.seeds().sql().contains("s.`p_age`"));
    }

    @Test
    void compile_multipleMatches_keepsIndependentSeedBindingsAndConfiguredProbeLimit() throws Exception {
        var plan = compile(schema(), "MATCH (a:person {name:$left})-[:knows*0]->(b:person) WHERE a.age>$low "
                        + "MATCH (c:person {name:$right})-[:created*0]->(d:software) WHERE c.age>$high AND a.age<c.age RETURN count(a)",
                Map.of("left", "marko", "right", "josh", "low", 18, "high", 30));
        assertEquals(List.of("marko", 18), plan.patterns().get(0).seeds().parameters());
        assertEquals(List.of("josh", 30), plan.patterns().get(1).seeds().parameters());
        assertEquals(List.of("marko", "josh", 18, 30), plan.result().parameters());
        assertEquals(1, plan.patterns().get(1).clause());
        assertEquals(2, plan.patterns().get(1).nodeStart());
        assertTrue(plan.patterns().stream().allMatch(pattern -> pattern.seeds().sql().endsWith(" LIMIT 8")));
    }

    @Test
    void compile_segments_preservesDirectionRangesAndMissingPropertyEligibility() throws Exception {
        var original = schema();
        var edges = new LinkedHashMap<>(original.edges());
        var knows = edges.get("knows");
        edges.put("NoWeight", GraphFixtures.mapping("bare", knows.id(), knows.from(), knows.to(), knows.src(), knows.dst(), Map.of()));
        var weight = new BigInteger("9007199254740993");
        var plan = compile(new Schema(original.vertices(), edges),
                "MATCH p=(a:person)<-[r:knows|NoWeight*0..2 {weight:$weight}]-(b:person)-[:created*0..1]->(c:software) RETURN count(p)",
                Map.of("weight", weight));
        var first = plan.segments().get(0);
        var second = plan.segments().get(1);
        assertEquals("IN", first.direction());
        assertEquals(0, first.minHops());
        assertEquals(2, first.maxHops());
        assertEquals("OUT", second.direction());
        assertEquals(0, second.minHops());
        assertEquals(1, second.maxHops());
        assertEquals("person", second.from());
        assertEquals("software", second.to());
        assertEquals(List.of("knows", "NoWeight"), first.relations().stream().map(VariablePath.Relation::label).toList());
        assertTrue(first.relations().get(0).eligible());
        assertEquals(List.of(new VariablePath.Filter("weight", weight)), first.relations().get(0).filters());
        assertSame(weight, first.relations().get(0).filters().getFirst().value());
        assertFalse(first.relations().get(1).eligible());
        assertTrue(first.relations().get(1).filters().isEmpty());
        assertTrue(plan.result().parameters().isEmpty());
    }

    @Test
    void compile_variableInlineValues_share4096BudgetWithoutCountingFixedInlineValuesTwice() throws Exception {
        String rules = String.join(" AND ", Collections.nCopies(4, "ANY(x IN r WHERE x.weight IN $values)"));
        String text = "MATCH p=(a:person {name:$name})-[fixed:knows {weight:$fixed}]->(b:person)"
                + "-[r:knows*0..1 {weight:$variable}]->(c:person) WHERE a.age IN $tail AND " + rules + " RETURN count(p)";
        var arguments = new HashMap<String, Object>(Map.of("name", "marko", "fixed", 0.5, "variable", 1.0,
                "values", Collections.nCopies(1000, 1), "tail", Collections.nCopies(93, 2)));
        var plan = compile(schema(), text, arguments);
        assertEquals(95, plan.result().parameters().size());
        assertEquals(4000, plan.listRules().stream().mapToInt(rule -> rule.evaluation().parameters().size()).sum());
        assertEquals(List.of(new VariablePath.Filter("weight", 1.0)), plan.segments().get(1).relations().getFirst().filters());
        arguments.put("tail", Collections.nCopies(94, 2));
        var failure = assertThrows(IllegalArgumentException.class, () -> compile(schema(), text, arguments));
        assertEquals("查询绑定值最多允许 4096 个", failure.getMessage());
    }

    static Stream<Arguments> invalidRanges() {
        String finite = "变长查询必须显式给出有限最大跳数";
        var many = new StringBuilder("MATCH (a:person)");
        for (int index = 0; index < 33; index++) many.append("-[:knows*0]->(n").append(index).append(":person)");
        return Stream.of(
                Arguments.of("MATCH (a:person)-[:knows*]->(b:person) RETURN count(*)", finite),
                Arguments.of("MATCH (a:person)-[:knows*1..]->(b:person) RETURN count(*)", finite),
                Arguments.of("MATCH (a:person)-[:knows*2..1]->(b:person) RETURN count(*)",
                        "变长跳数必须是非负整数，且最小值不大于最大值，最大值不超过 3"),
                Arguments.of("MATCH (a:person)-[:knows*2]->(b:person)-[:knows*2]->(c:person) RETURN count(*)",
                        "整条 Frontier 路径最大跳数之和不能超过 3"),
                Arguments.of(many + " RETURN count(*)", "Frontier 最多支持 32 个关系段"));
    }

    @ParameterizedTest
    @MethodSource("invalidRanges")
    void compile_invalidRanges_preservesExactErrors(String query, String expected) throws Exception {
        var failure = assertThrows(IllegalArgumentException.class, () -> compile(schema(), query, Map.of()));
        assertEquals(expected, failure.getMessage());
    }

    @Test
    void predicate_failedNestedQuantifier_clearsLocalShadowWithoutChangingGlobalBinding() throws Exception {
        var source = schema();
        var syntax = CypherSyntax.parse("MATCH (a:person)-[r:knows*0]->(b) WHERE ALL(a IN r WHERE ANY(x IN r WHERE true)) RETURN a")
                .statement().query();
        var node = syntax.matchClause(0).pattern(0).node(0);
        var binding = new QueryBindings(false);
        var global = binding.bind("v0", node.var, node.label, source.vertices(), false);
        var lists = new ListPredicatePlanner();
        lists.register("r", new VariablePath.ListSource(VariablePath.ValueKind.EDGES, 0, false, List.of("knows")), Map.of("knows", source.edges().get("knows")));
        var conditions = new QueryPredicates(QueryParameters.validate(Map.of()), binding, lists);
        var failure = assertThrows(IllegalArgumentException.class, () -> conditions.predicate(syntax.matchClause(0).predicate()));
        assertEquals("当前不支持嵌套列表量词", failure.getMessage());
        assertNull(binding.localScan());
        assertNull(binding.localName());
        assertSame(global, binding.variable(node.var));
        assertTrue(lists.localScans().isEmpty());
    }
}
