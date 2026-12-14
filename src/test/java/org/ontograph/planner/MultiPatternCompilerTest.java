package org.ontograph.planner;

import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多模式的身份连接、变量作用域与预算必须在借用连接前确定。
 */
class MultiPatternCompilerTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    @Test
    void compile_fixedPatterns_shareNativeNodeIdentityAndKeepEachPathShape() throws Exception {
        var query = Compiler.compile(schema(), "MATCH p=(a:person)-[r:knows]->(b:person), q=(b)-[s:created]->(c:software) "
                + "WHERE a.age > b.age RETURN p,q,b,r,s,length(p),length(q),count(DISTINCT p)", Map.of(), 501);
        var plan = assertInstanceOf(Compiler.Plan.class, query.execution());
        assertEquals(List.of("p", "q", "b", "r", "s", "length(p)", "length(q)", "count(DISTINCTp)"), query.columns());
        assertTrue(plan.sql().contains("CROSS JOIN"));
        assertTrue(plan.sql().contains("v0.`p_age` > v1.`p_age`"));
        assertTrue(plan.sql().contains("NOT ("), "同一 MATCH 中不同模式的边不能重复");
        assertFalse(plan.sql().contains(".gid ="));
        assertTrue(plan.parameters().isEmpty());
        assertEquals(2, plan.shape().columns().stream().filter(ResultShape.Path.class::isInstance).count());
        assertEquals(3, ((ResultShape.Path) plan.shape().columns().getFirst()).elements().size());
        assertEquals(3, ((ResultShape.Path) plan.shape().columns().get(1)).elements().size());
    }

    @Test
    void compile_multipleMatchClauses_keepWhereScopeAndAllowRelationshipReuse() throws Exception {
        var plan = Compiler.compile(schema(), "MATCH (a:person {name:$name})-[r:knows]->(b) WHERE a.age>1 "
                + "MATCH (a)-[r:knows]->(b) WHERE b.age<a.age RETURN r,a.name", Map.of("name", "marko"), 501);
        var sql = ((Compiler.Plan) plan.execution()).sql();
        assertFalse(sql.contains("NOT ("));
        assertEquals(2, ((Compiler.Plan) plan.execution()).parameters().size());
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(),
                "MATCH (a:person) WHERE b.age>1 MATCH (b:person) RETURN a"));
    }

    @Test
    void compile_variablePatterns_preserveOffsetsSharedBindingsAndPathColumns() throws Exception {
        var query = Compiler.compile(schema(), "MATCH p=(a:person {name:'marko'})-[r:knows*0..2]->(b), "
                + "q=(b)-[s:created*0..1]->(c) RETURN p,q,r,s,length(p),length(q),count(DISTINCT b)", Map.of(), 501);
        var plan = assertInstanceOf(VariablePath.class, query.execution());
        assertEquals(2, plan.patterns().size());
        assertEquals(4, plan.nodeTypes().size());
        assertEquals(2, plan.patterns().get(1).nodeStart());
        assertEquals(1, plan.patterns().get(1).segmentStart());
        assertEquals(Map.of(2, 1), plan.sharedNodes());
        assertTrue(plan.result().sql().contains("m.path_id_1"));
        assertTrue(plan.result().sql().contains("m.hops_1"));
        assertTrue(plan.result().sql().contains("m.trail_1"));
        var repeated = (VariablePath) Compiler.compile(schema(),
                "MATCH (a:person)-[r:knows*0..2]->(b) MATCH (a)-[r:knows*0..2]->(b) RETURN r", Map.of(), 501).execution();
        assertEquals(Map.of(1, 0), repeated.sharedEdges());
        assertEquals(1, repeated.patterns().get(1).clause());
        assertTrue(repeated.result().sql().contains("m.trail_0 = m.trail_1"));
    }

    @Test
    void compile_invalidBindingsAndExpansion_rejectBeforeExecution() throws Exception {
        for (String query : List.of(
                "MATCH (a:person)-[a:knows]->(b) RETURN a",
                "MATCH p=(a:person), p=(b:person) RETURN p",
                "MATCH a=(a:person) RETURN a",
                "MATCH (a:person)-[r:knows*0]->(b) MATCH (a)-[r:knows]->(b) RETURN r",
                "MATCH (a:person)-[:knows*1..9]->(b), (b)-[:knows*1..9]->(c) RETURN c",
                "MATCH " + String.join(",", Collections.nCopies(33, "(:person)")) + " RETURN count(*)"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), query, Map.of(), 501), query);
    }
}
