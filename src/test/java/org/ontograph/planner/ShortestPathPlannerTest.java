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
import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 经公开编译入口检查BFS计划，不以执行器恰好返回某个结果代替计划及依赖合同。
 */
class ShortestPathPlannerTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private String query(String projection) {
        return "MATCH (a:person {name:'marko'}), (b:software {name:'lop'}), "
                + "p=shortestPath((a)-[:knows|created*..3 {weight:1.25}]->(b)) RETURN " + projection;
    }

    @Test
    void compile_keepsCompositeEndpointOrderEligibilityDirectionAndSearchBudget() {
        var original = CompositeKeyTest.schema();
        var edges = new LinkedHashMap<>(original.edges());
        var edge = original.edges().get("R");
        edges.put("Bare", GraphFixtures.mapping(edge.table(), null, edge.from(), edge.to(), null, null, Map.of(),
                edge.ids(), edge.sources(), edge.targets()));
        var schema = new Schema(original.vertices(), edges);
        var start = new BigInteger("9223372036854775808");
        var finish = new BigDecimal("2.000");
        var limits = new ShortestPathLimits(17, 29, 2, 1500);
        var result = Compiler.compile(schema,
                "MATCH (a:Person {localId:$start,site:$site}), (b:Person {site:$site,localId:$finish}), "
                        + "p=shortestPath((a)<-[:R|Bare|:R*..0 {weight:$weight}]-(b)) RETURN p AS route,length(p) AS hops",
                Map.of("start", start, "finish", finish, "site", "图", "weight", new BigDecimal("1.250")),
                501, TraversalLimits.DEFAULT, limits);
        var plan = assertInstanceOf(ShortestPath.class, result.execution());
        assertSame(limits, plan.limits());
        assertEquals(ShortestPath.Direction.IN, plan.direction());
        assertEquals(0, plan.maxHops());
        assertEquals(List.of("route", "hops"), result.columns());
        assertEquals(List.of("R", "Bare"), plan.relations().stream().map(value -> value.label()).toList());
        assertTrue(plan.relations().getFirst().eligible());
        assertFalse(plan.relations().getLast().eligible());
        assertEquals(new BigDecimal("1.250"), plan.relations().getFirst().filters().getFirst().value());
        assertEquals(List.of(start, "图"), plan.start().parameters());
        assertEquals(List.of("图", finish), plan.finish().parameters());
        assertSame(start, plan.start().parameters().getFirst());
        assertSame(finish, plan.finish().parameters().getLast());
        for (var endpoint : List.of(plan.start(), plan.finish())) {
            assertTrue(endpoint.sql().startsWith("SELECT `site`,`local_id` FROM `internal`.`graph_demo`.`people`"));
            assertTrue(endpoint.sql().endsWith("LIMIT 2"));
            assertEquals(2, assertInstanceOf(ResultShape.Key.class, endpoint.shape().columns().getFirst()).width());
        }
    }

    static Stream<Arguments> projections() {
        return Stream.of(
                Arguments.of("length(p)", Set.of("name"), Set.of("name")),
                Arguments.of("a.age", Set.of("name", "age"), Set.of("name")),
                Arguments.of("a", Set.of("name", "age"), Set.of("name")),
                Arguments.of("relationships(p)", Set.of("name"), Set.of("name")),
                Arguments.of("nodes(p)", Set.of("name", "age"), Set.of("name", "lang")),
                Arguments.of("p", Set.of("name", "age"), Set.of("name", "lang"))
        );
    }

    @ParameterizedTest
    @MethodSource("projections")
    void analyze_onlyRecordsPropertiesNeededByEndpointsFiltersAndSelectedProjection(String projection, Set<String> person, Set<String> software) throws Exception {
        var analysis = Compiler.analyze(schema(), query(projection), Map.of(), 501, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
        assertEquals(person, analysis.bindings().vertices().get("person").properties().keySet());
        assertEquals(software, analysis.bindings().vertices().get("software").properties().keySet());
        assertEquals(Set.of("knows", "created"), analysis.bindings().edges().keySet());
        assertEquals(Map.of("weight", "weight"), analysis.bindings().edges().get("created").properties());
        assertEquals(analysis.query(), Compiler.compile(schema(), query(projection), Map.of(), 501));
    }

    static Stream<Arguments> invalidParameters() {
        String scalar = " 必须是数值或字符串，不能为 null 或嵌套列表";
        return Stream.of(
                Arguments.of(Map.of("bad-name", "x"), "parameters 的键必须是省略美元符号的合法参数名"),
                Arguments.of(Collections.singletonMap("value", null), "parameters.value" + scalar),
                Arguments.of(Map.of("value", true), "parameters.value" + scalar),
                Arguments.of(Map.of("value", List.of(List.of("nested"))), "parameters.value" + scalar),
                Arguments.of(Map.of("value", Double.NaN), "parameters.value 必须是有限数值"),
                Arguments.of(Map.of("value", Float.POSITIVE_INFINITY), "parameters.value 必须是有限数值")
        );
    }

    @ParameterizedTest
    @MethodSource("invalidParameters")
    void compile_sharedParameterGuardPrecedesParsingAndBothPlanBranches(Map<String, Object> parameters, String message) throws Exception {
        var schema = schema();
        for (String cypher : List.of("NOT CYPHER", "MATCH (n:person) RETURN n", query("p")))
            assertEquals(message, assertThrows(IllegalArgumentException.class,
                    () -> Compiler.compile(schema, cypher, parameters, 501)).getMessage());
    }
}
