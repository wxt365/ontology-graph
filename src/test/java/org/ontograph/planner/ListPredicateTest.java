package org.ontograph.planner;

import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.frontier.VariablePathTest;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.ontograph.executor.frontier.VariablePathTest.rows;

/**
 * 量词计划的参数次序、局部作用域及空成员关系不能依赖真实 SQL 恰好返回预期值。
 */
class ListPredicateTest {
    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private VariablePath compile(String query, Map<String, Object> arguments) throws Exception {
        return (VariablePath) Compiler.compile(schema(), query, arguments, 501).execution();
    }

    @Test
    void compile_quantifiers_shareMembershipAndSeparateTruthParametersFromFinalWhere() throws Exception {
        var plan = compile("MATCH p=(a:person {name:$name})-[r:knows*0..2]->(b) WHERE a.age>$age "
                        + "AND ALL(x IN r WHERE x.weight>$min AND x.weight<a.age) "
                        + "AND ANY(y IN r WHERE y.weight IN $weights) AND length(p)>$hops RETURN count(p)",
                Map.of("name", "marko", "age", 18, "min", 0.5, "weights", List.of(1, 2), "hops", 0));
        assertEquals(2, plan.listRules().size());
        assertEquals(plan.listRules().get(0).membershipTable(), plan.listRules().get(1).membershipTable());
        assertEquals(List.of(0.5), plan.listRules().get(0).evaluation().parameters());
        assertEquals(List.of(1, 2), plan.listRules().get(1).evaluation().parameters());
        assertEquals(List.of("marko", 18, 0), plan.result().parameters());
        assertEquals(List.of("marko", 18), plan.seeds().parameters());
        assertTrue(plan.listRules().get(0).evaluation().sql().contains("l0.`p_weight` < v0.`p_age`"));
        assertTrue(plan.listRules().get(1).evaluation().sql().contains("GROUP BY match_id"));
        assertTrue(plan.result().sql().contains("m.hops > ?"));
    }

    @Test
    void compile_nodesAndRelationships_supportFixedPathsAndPreserveListKinds() throws Exception {
        var plan = compile("MATCH p=(a:person)-[:created]->(b:software) WHERE ALL(x IN nodes(p) WHERE x.name IS NOT NULL) "
                + "AND SINGLE(e IN relationships(p) WHERE e.weight>0) RETURN p", Map.of());
        assertTrue(plan.listRules().get(0).source().vertices());
        assertFalse(plan.listRules().get(1).source().vertices());
        assertEquals(VariablePath.ValueKind.PATH, plan.listRules().get(0).source().kind());
        assertEquals(List.of("created"), plan.listRules().get(1).source().labels());
        assertEquals(0, plan.listRules().get(1).source().index());
        assertTrue(plan.seeds().parameters().isEmpty());
    }

    @Test
    void compile_localScopeAndInvalidSources_failBeforeDatabaseAccess() throws Exception {
        assertNotNull(compile("MATCH (a:person)-[r:knows*0..1]->(b) WHERE ALL(a IN r WHERE a.weight>0) AND a.age>18 RETURN a", Map.of()));
        for (String query : List.of(
                "MATCH (a:person)-[r:knows*0]->(b) WHERE ALL(x IN r WHERE x.weight>0) AND x.weight>0 RETURN a",
                "MATCH (a:person) WHERE ALL(x IN a WHERE x.name='a') RETURN a",
                "MATCH (a:person)-[r:knows]->(b) WHERE ALL(x IN r WHERE x.weight>0) RETURN a",
                "MATCH (a:person)-[r:knows*0]->(b) WHERE ALL(x IN r WHERE ANY(y IN r WHERE y.weight>x.weight)) RETURN a",
                "MATCH (a:person) WHERE ALL(x IN nodes(p) WHERE x.name='a') MATCH p=(b:person) RETURN p",
                "MATCH p=(a:person) WHERE ALL(p IN nodes(p) WHERE length(p)>0) RETURN p"))
            assertThrows(IllegalArgumentException.class, () -> Compiler.compile(schema(), query, Map.of(), 501), query);
    }

    @Test
    void compile_quantifierCountAndBindings_shareInputLimits() throws Exception {
        String start = "MATCH (a:person)-[r:knows*0]->(b) WHERE ";
        var expressions = new ArrayList<String>();
        for (int index = 0; index < 32; index++)
            expressions.add(List.of("ALL", "ANY", "NONE", "SINGLE").get(index % 4) + "(x IN r WHERE true)");
        var allowed = compile(start + String.join(" AND ", expressions) + " RETURN count(*)", Map.of());
        assertEquals(32, allowed.listRules().size());
        assertEquals(1, allowed.listRules().stream().map(VariablePath.ListRule::membershipTable).distinct().count(),
                "来源共享不会合并量词表达式，32个表达式仍分别计数");
        var tooMany = assertThrows(IllegalArgumentException.class, () -> compile(start
                + String.join(" AND ", Collections.nCopies(33, "ALL(x IN r WHERE true)")) + " RETURN a", Map.of()));
        assertEquals("列表量词最多允许 32 个", tooMany.getMessage());
        var expanded = assertThrows(IllegalArgumentException.class, () -> compile(start
                        + String.join(" AND ", Collections.nCopies(5, "ANY(x IN r WHERE x.weight IN $values)")) + " RETURN a",
                Map.of("values", Collections.nCopies(1000, 1))));
        assertTrue(expanded.getMessage().contains("4096"));
    }

    @Test
    void compile_emptyRelationshipDomain_keepsNullablePropertyColumns() throws Exception {
        var original = schema();
        var query = Compiler.compile(new Schema(original.vertices(), Map.of()),
                "MATCH p=(a:person) WHERE ALL(e IN relationships(p) WHERE e.missing>1) RETURN count(p)", Map.of(), 501);
        var plan = (VariablePath) query.execution();
        assertTrue(plan.listRules().getFirst().source().labels().isEmpty());
        assertTrue(plan.listRules().getFirst().evaluation().sql().contains("NULL AS `p_missing`"));
        assertTrue(plan.listRules().getFirst().evaluation().sql().contains("ON (1=0)"));
    }

    @Test
    void compile_wideScanMatrix_rejectsBeforeRenderingQuadraticSql() throws Exception {
        var original = schema();
        var types = new LinkedHashMap<String, Schema.Mapping>();
        for (int index = 0; index < 600; index++) types.put("V" + index, original.vertices().get("person"));
        var failure = assertThrows(IllegalArgumentException.class, () -> Compiler.compile(new Schema(types, Map.of()),
                "MATCH p=(a) WHERE ALL(x IN nodes(p) WHERE x.name IS NOT NULL) RETURN count(p)", Map.of(), 501));
        assertTrue(failure.getMessage().contains("扫描展开最多 131072"));
    }

    @Test
    void execute_emptyMemberList_keepsCandidateKeysAndTruthParameterInOrder() throws Exception {
        var plan = compile("MATCH p=(a:person)-[r:knows*0]->(b) WHERE ALL(e IN r WHERE e.weight>$min) RETURN count(p)", Map.of("min", 1));
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var result = mock(PreparedStatement.class);
        var id = new BigInteger("9223372036854775808");
        var seeds = rows(List.of(List.of(id)), 1);
        var totals = rows(List.of(List.of(1L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(seed, result);
        when(seed.executeQuery()).thenReturn(seeds);
        when(result.executeQuery()).thenReturn(totals);
        assertEquals(List.of(List.of(1L)), plan.execute(db, new QueryCancellation()));
        verify(result).setBigDecimal(1, new java.math.BigDecimal(id));
        verify(result).setBigDecimal(2, new java.math.BigDecimal(id));
        verify(result).setObject(3, 1);
        verify(db, times(2)).prepareStatement(anyString());
        verify(seed).close();
        verify(result).close();
    }

    @Test
    void execute_sharedMembership_bindsNativeEdgeOnceBeforeBothRuleParameters() throws Exception {
        var plan = compile("MATCH p=(a:person {name:$name})-[r:knows*1]->(b) WHERE ALL(e IN r WHERE e.weight>$min) "
                + "AND ANY(e IN r WHERE e.weight<$max) RETURN count(p)", Map.of("name", "marko", "min", 0, "max", 2));
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var neighbors = mock(PreparedStatement.class);
        var result = mock(PreparedStatement.class);
        var edge = new BigInteger("9223372036854775810");
        var seeds = rows(List.of(List.of("1")), 1);
        var adjacent = rows(List.of(List.of("1", "2", edge)), 3);
        var totals = rows(List.of(List.of(1L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(seed, neighbors, result);
        when(seed.executeQuery()).thenReturn(seeds);
        when(neighbors.executeQuery()).thenReturn(adjacent);
        when(result.executeQuery()).thenReturn(totals);
        assertEquals(List.of(List.of(1L)), plan.execute(db, new QueryCancellation()));
        verify(result).setObject(1, "1");
        verify(result).setObject(2, "2");
        verify(result).setBigDecimal(3, new java.math.BigDecimal(edge));
        verify(result).setObject(4, 0);
        verify(result).setObject(5, 2);
        verify(result).setObject(6, "marko");
        var sql = ArgumentCaptor.forClass(String.class);
        verify(db, times(3)).prepareStatement(sql.capture());
        String finalSql = sql.getAllValues().getLast();
        assertEquals(1, finalSql.split("`" + plan.listRules().getFirst().membershipTable() + "` AS", -1).length - 1);
        verify(result).close();
        verify(neighbors).close();
        verify(seed).close();
    }

    @Test
    void execute_membershipBindings_shareTheFinalCandidateBudget() throws Exception {
        var query = new StringBuilder("MATCH p=(a:person)");
        for (int index = 0; index < 32; index++) query.append("-[:knows*0]->(n").append(index).append(":person)");
        var plan = compile(query + " WHERE ALL(x IN nodes(p) WHERE true) RETURN count(p)", Map.of());
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var values = new ArrayList<List<Object>>();
        // 候选本身绑定 990×33=32670 个值，增加列表成员后才越过 32768，不能另开一份额度。
        for (int index = 0; index < 990; index++) values.add(List.of("v" + index));
        var seeds = rows(values, 1);
        when(db.prepareStatement(anyString())).thenReturn(seed);
        when(seed.executeQuery()).thenReturn(seeds);
        var failure = assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        assertTrue(failure.getMessage().contains("最终 SQL 绑定值"));
        verify(db, times(1)).prepareStatement(anyString());
        verify(seed).close();
    }
}
