package org.ontograph.planner;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图值占用多列后，公开列序、排序位置、依赖及物化位置仍须相互对应。
 */
class ProjectionPlannerTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    @Test
    void compile_scalarAliasAfterCompositeElements_usesFlatPositionAndKeepsLogicalShapes() {
        var query = Compiler.compile(CompositeKeyTest.schema(),
                "MATCH (a:Person)-[r:R]->(b:Person) RETURN a,b.name AS title,r,count(*) AS total ORDER BY title", Map.of(), 501);
        var plan = assertInstanceOf(Compiler.Plan.class, query.execution());
        assertEquals(List.of("a", "title", "r", "total"), query.columns());
        assertEquals(List.of(6, 1, 8, 1), plan.shape().columns().stream().map(ResultShape.Column::width).toList());
        assertInstanceOf(ResultShape.Element.class, plan.shape().columns().get(0));
        assertInstanceOf(ResultShape.Element.class, plan.shape().columns().get(2));
        assertTrue(plan.sql().endsWith(" ORDER BY v1.`p_name` ASC NULLS LAST LIMIT 501"));
        assertTrue(plan.sql().contains(" GROUP BY "));
    }

    @Test
    void analyze_frontierMixedGraphValues_keepsLogicalMaterializationPositionsAndWholeDependencies() throws Exception {
        var analysis = Compiler.analyze(schema(), "MATCH p=(a:person)-[r:knows*0..2]->(b:person) "
                        + "RETURN a,p,a.name AS title,r,length(p) AS hops,count(DISTINCT b) AS total ORDER BY toInteger(hops) DESC LIMIT 7",
                Map.of(), 501, TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT);
        var query = analysis.query();
        var plan = assertInstanceOf(VariablePath.class, query.execution());
        assertEquals(List.of("a", "p", "title", "r", "hops", "total"), query.columns());
        assertEquals(Map.of(1, VariablePath.ValueKind.PATH, 3, VariablePath.ValueKind.EDGES), plan.valueColumns());
        assertEquals(List.of(4, 1, 1, 1, 1, 1), plan.result().shape().columns().stream().map(ResultShape.Column::width).toList());
        assertTrue(plan.result().sql().endsWith(" ORDER BY TRY_CAST(m.hops AS BIGINT) DESC NULLS FIRST LIMIT 7"));
        assertEquals(7, plan.returnLimit());
        assertEquals(Set.of("person"), analysis.bindings().vertices().keySet());
        assertEquals(Set.of("name", "age"), analysis.bindings().vertices().get("person").properties().keySet());
        assertEquals(Set.of("knows"), analysis.bindings().edges().keySet());
        assertEquals(Set.of("weight"), analysis.bindings().edges().get("knows").properties().keySet());
    }

    @Test
    void compile_fixedPathWithAggregate_keepsPathShapeAndScalarAlias() throws Exception {
        var query = Compiler.compile(schema(), "MATCH p=(a:person)-[:created]->(b:software) "
                + "RETURN p,length(p) AS hops,count(DISTINCT p) AS total ORDER BY hops", Map.of(), 501);
        var plan = assertInstanceOf(Compiler.Plan.class, query.execution());
        assertEquals(List.of("p", "hops", "total"), query.columns());
        var path = assertInstanceOf(ResultShape.Path.class, plan.shape().columns().getFirst());
        assertEquals(3, path.elements().size());
        assertEquals(List.of(13, 1, 1), plan.shape().columns().stream().map(ResultShape.Column::width).toList());
        assertTrue(plan.sql().contains("COUNT(DISTINCT CASE "));
        assertTrue(plan.sql().endsWith(" ORDER BY CAST(1 AS INT) ASC NULLS LAST LIMIT 501"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compile_distinctElementCounts_afterNativeProjection_preserveIdentityIndexes(boolean frontier) {
        var query = Compiler.compile(CompositeKeyTest.schema(), "MATCH (a:Person)-[r:R]->(b:Person)"
                + (frontier ? "-[:R*0]->(c:Person)" : "")
                + " RETURN r,a,count(DISTINCT a) AS vertexCount,count(DISTINCT r) AS edgeCount ORDER BY vertexCount", Map.of(), 501);
        var plan = frontier ? assertInstanceOf(VariablePath.class, query.execution()).result()
                : assertInstanceOf(Compiler.Plan.class, query.execution());
        assertEquals(List.of("r", "a", "vertexCount", "edgeCount"), query.columns());
        assertEquals(List.of(8, 6, 1, 1), plan.shape().columns().stream().map(ResultShape.Column::width).toList());
        if (frontier) {
            assertTrue(plan.sql().contains("MULTI_DISTINCT_COUNT(m.node_token_0)"));
            assertTrue(plan.sql().contains("MULTI_DISTINCT_COUNT(m.edge_token_0)"));
            assertTrue(plan.sql().endsWith(" ORDER BY MULTI_DISTINCT_COUNT(m.node_token_0) ASC NULLS LAST LIMIT 501"));
        } else {
            assertTrue(plan.sql().contains("COUNT(DISTINCT v0.`obj_"));
            assertTrue(plan.sql().contains("COUNT(DISTINCT e0.`obj_"));
        }
    }

    @Test
    void compile_flatProjectionLimit_accepts2048ColumnsAndRejectsNextProperty() {
        var properties = new LinkedHashMap<String, String>();
        for (int index = 0; index < 2046; index++) properties.put("p" + index, "col" + index);
        var mapping = GraphFixtures.mapping("people", "id", null, null, null, null, properties);
        var plan = Compiler.compile(new Schema(Map.of("Wide", mapping), Map.of()), "MATCH (n:Wide) RETURN n");
        assertEquals(2048, plan.shape().columns().getFirst().width());
        properties.put("overflow", "overflow");
        var wider = GraphFixtures.mapping("people", "id", null, null, null, null, properties);
        var failure = assertThrows(IllegalArgumentException.class, () -> Compiler.compile(
                new Schema(Map.of("Wide", wider), Map.of()), "MATCH (n:Wide) RETURN n"));
        assertEquals("返回属性过多，Doris 扁平投影最多 2048 列", failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"0,9223372036854775807,0", "9223372036854775808,0,7"})
    void compile_paging_preservesExactIntegerBoundaryAndEffectiveLimit(String requested, String skip, int effective) throws Exception {
        var query = Compiler.compile(schema(), "MATCH (n:person) RETURN n.name SKIP " + skip + " LIMIT " + requested, Map.of(), 7);
        var plan = assertInstanceOf(Compiler.Plan.class, query.execution());
        assertTrue(plan.sql().endsWith(" LIMIT " + effective + " OFFSET " + skip));
    }

    static Stream<Arguments> invalidOutputs() {
        return Stream.of(
                Arguments.of("n.name AS same,n.age AS same ORDER BY same LIMIT -1", "排序别名不存在或有歧义 same"),
                Arguments.of("n AS entity ORDER BY entity LIMIT -1", "图元素不能直接排序，请指定属性"),
                Arguments.of("n.name,count(*) ORDER BY n.age LIMIT -1", "聚合排序字段必须是分组字段"),
                Arguments.of("DISTINCT n.name ORDER BY n.age SKIP -1", "DISTINCT 排序必须引用已返回的标量属性或别名"),
                Arguments.of("length(missing) ORDER BY unknown LIMIT -1", "length 必须引用已定义的路径变量"),
                Arguments.of("sum(n) ORDER BY unknown LIMIT -1", "SUM 必须使用属性参数"),
                Arguments.of("n.name SKIP -1 LIMIT -1", "LIMIT 必须是非负整数"));
    }

    @ParameterizedTest
    @MethodSource("invalidOutputs")
    void compile_invalidProjectionSortAndPaging_preservesErrorPriority(String output, String expected) throws Exception {
        var failure = assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), "MATCH (n:person) RETURN " + output));
        assertEquals(expected, failure.getMessage());
    }
}
