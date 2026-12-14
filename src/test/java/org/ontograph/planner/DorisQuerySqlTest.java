package org.ontograph.planner;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 从公开入口约束两种策略的SQL装配边界，完整SQL仍与提取前固定合同对照。
 */
class DorisQuerySqlTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private Compiler.Plan result(Compiler.ReadQuery query, boolean frontier) {
        return frontier ? assertInstanceOf(VariablePath.class, query.execution()).result()
                : assertInstanceOf(Compiler.Plan.class, query.execution());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void compile_filterAndOrderOnlyColumns_preserveBindingsEffectiveLimitAndExplicitOffset(boolean frontier, boolean offset) throws Exception {
        var minimum = new BigDecimal("18.50");
        var query = Compiler.compile(schema(), "MATCH (a:person {name:$name})-[r:knows" + (frontier ? "*1" : "")
                + "]->(b:person) WHERE b.age>$minimum AND b.age<$maximum RETURN a.name AS name ORDER BY b.age DESC"
                + (offset ? " SKIP 0" : "") + " LIMIT 11", Map.of("name", "marko", "minimum", minimum, "maximum", 99L), 7);
        var plan = result(query, frontier);
        assertEquals(List.of("marko", minimum, 99L), plan.parameters());
        assertSame(minimum, plan.parameters().get(1));
        assertEquals(List.of("name"), query.columns());
        assertEquals(List.of(new ResultShape.Scalar()), plan.shape().columns());
        assertTrue(plan.sql().contains("`age` AS `p_age`"), "仅用于过滤和排序的列也必须在扫描渲染前登记");
        assertTrue(plan.sql().endsWith(" ORDER BY v1.`p_age` DESC NULLS FIRST LIMIT 7" + (offset ? " OFFSET 0" : "")));
        assertFalse(plan.sql().contains(" GROUP BY "));
        if (frontier) assertEquals(List.of("marko"), ((VariablePath) query.execution()).seeds().parameters());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compile_groupedResult_keepsClauseOrderAndAggregateAlias(boolean frontier) throws Exception {
        var query = Compiler.compile(schema(), "MATCH (a:person)-[:knows" + (frontier ? "*1" : "")
                        + "]->(b:person) WHERE b.age>$minimum RETURN a.name AS name,count(b) AS total ORDER BY total DESC SKIP 3 LIMIT 5",
                Map.of("minimum", 18), 501);
        var plan = result(query, frontier);
        assertEquals(List.of(18), plan.parameters());
        assertEquals(List.of("name", "total"), query.columns());
        assertEquals(2, plan.shape().columns().size());
        assertTrue(plan.sql().endsWith(" WHERE (v1.`p_age` > ?) GROUP BY v0.`p_name` ORDER BY COUNT("
                + (frontier ? "m.node_token_1" : "v1.gid") + ") DESC NULLS FIRST LIMIT 5 OFFSET 3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"OUT", "IN", "BOTH"})
    void compile_frontierFixedEdgeAfterIndependentPattern_keepsOffsetsDirectionsAndNativeComponents(String direction) {
        String fixed = switch (direction) {
            case "OUT" -> "-[r:R]->";
            case "IN" -> "<-[r:R]-";
            default -> "-[r:R]-";
        };
        var query = Compiler.compile(CompositeKeyTest.schema(), "MATCH (x:Person), p=(a:Person)" + fixed
                + "(b:Person)-[:R*0]->(c:Person) RETURN r", Map.of(), 501);
        var plan = assertInstanceOf(VariablePath.class, query.execution());
        String sql = plan.result().sql();
        assertEquals(2, plan.patterns().size());
        assertEquals(1, plan.patterns().get(1).nodeStart());
        assertCandidateKey(sql, "e0", "edge_0_0");
        var edgeColumns = nativeColumns(sql, "e0");
        var nodeColumns = nativeColumns(sql, "v1");
        var orientations = new HashSet<List<String>>();
        var endpoint = Pattern.compile("v1.`(obj_\\d+)` = e0.`(obj_\\d+)` AND v1.`(obj_\\d+)` = e0.`(obj_\\d+)`").matcher(sql);
        while (endpoint.find()) {
            assertEquals(List.of("site", "local_id"), List.of(nodeColumns.get(endpoint.group(1)), nodeColumns.get(endpoint.group(3))));
            orientations.add(List.of(edgeColumns.get(endpoint.group(2)), edgeColumns.get(endpoint.group(4))));
        }
        assertEquals(!direction.equals("IN"), orientations.contains(List.of("source_site", "source_id")));
        assertEquals(!direction.equals("OUT"), orientations.contains(List.of("target_site", "target_id")));
        assertCandidateKey(sql, "v2", "node_2_0");
        assertFalse(sql.contains(".gid ="));
        assertFalse(sql.contains(" e1 ON "), "变长段由Frontier展开，不能作为固定边再联接源表");
        assertInstanceOf(ResultShape.Element.class, plan.result().shape().columns().getFirst());
    }

    /**
     * 依据夹具中物理列的来源核对关联，不假定 obj_N 的分配编号。
     */
    private Map<String, String> nativeColumns(String sql, String alias) {
        int end = sql.indexOf(") " + alias + " ");
        assertTrue(end >= 0, sql);
        String source = sql.substring(sql.lastIndexOf("(SELECT ", end), end);
        var columns = new HashMap<String, String>();
        var matcher = Pattern.compile("`([^`]+)` AS `(obj_\\d+)`").matcher(source);
        while (matcher.find()) columns.put(matcher.group(2), matcher.group(1));
        return columns;
    }

    private void assertCandidateKey(String sql, String alias, String candidate) {
        var columns = nativeColumns(sql, alias);
        var key = Pattern.compile(alias + ".`(obj_\\d+)` = m." + candidate + "_0 AND "
                + alias + ".`(obj_\\d+)` = m." + candidate + "_1").matcher(sql);
        assertTrue(key.find(), sql);
        assertEquals(List.of("site", "local_id"), List.of(columns.get(key.group(1)), columns.get(key.group(2))));
    }

    @Test
    void compile_frontierEmptyFixedDomain_keepsUnsatisfiableJoinAndAggregate() throws Exception {
        var source = schema();
        var query = Compiler.compile(new Schema(source.vertices(), Map.of()),
                "MATCH (a:person)-[]->(b:person)-[*0]->(c:person) RETURN count(*)", Map.of(), 501);
        var plan = assertInstanceOf(VariablePath.class, query.execution());
        assertTrue(plan.result().sql().startsWith("SELECT COUNT(*)"));
        assertTrue(plan.result().sql().contains(" e0 ON (1=0)"));
        assertFalse(plan.result().sql().contains(" e1 ON "));
        assertTrue(plan.result().parameters().isEmpty());
    }
}
