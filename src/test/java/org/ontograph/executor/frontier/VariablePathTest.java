package org.ontograph.executor.frontier;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import org.junit.jupiter.api.Test;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class VariablePathTest {
    @Test void execute_emptyRelations_countProjectionCellsBeforeFinalSqlWithoutLosingAggregation() throws Exception {
        var original = schema();
        record Case(String query, boolean seed, Schema mapping, int cells) {}
        // 空候选7列；零跳候选含match_id共8列，空边成员关系3列且共享来源只计一次。
        var cases = List.of(
                new Case("MATCH (a:person)-[:knows*0]->(b:person) RETURN count(*)", false, original, 7),
                new Case("MATCH p=(a:person)-[r:knows*0]->(b:person) WHERE ALL(e IN r WHERE true) RETURN count(*)", true, original, 11),
                new Case("MATCH p=(a:person)-[r:knows*0]->(b:person) WHERE ALL(e IN r WHERE true) RETURN count(*)", false, original, 11),
                new Case("MATCH p=(a:person)-[r:knows*0]->(b:person) WHERE ALL(e IN r WHERE true) AND NONE(e IN r WHERE false) RETURN count(*)", true, original, 11),
                new Case("MATCH p=(a:person) WHERE ALL(e IN relationships(p) WHERE true) RETURN count(*)", true,
                        new Schema(original.vertices(), Map.of()), 7));
        for (var fixture : cases) {
            var plan = (VariablePath) Compiler.compile(fixture.mapping, fixture.query, Map.of(), 501).execution();
            for (int cells : List.of(fixture.cells, fixture.cells - 1)) {
                var db = mock(Connection.class);
                var seed = mock(PreparedStatement.class);
                var result = mock(PreparedStatement.class);
                when(db.prepareStatement(anyString())).thenReturn(seed, result);
                var seedRows = rows(fixture.seed ? List.of(List.of("1")) : List.of(), 1);
                var totals = rows(List.of(List.of(fixture.seed ? 1L : 0L)), 1);
                when(seed.executeQuery()).thenReturn(seedRows);
                when(result.executeQuery()).thenReturn(totals);
                var limits = new Query.ExecutionLimits(30, Query.MAX_ROW_BYTES, Query.MAX_RESULT_BYTES, 32768, cells);
                if (cells == fixture.cells) {
                    assertEquals(List.of(List.of(fixture.seed ? 1L : 0L)), plan.execute(db, new QueryCancellation(), limits), fixture.query);
                    verify(result).executeQuery();
                } else {
                    var error = assertThrows(Query.TraversalLimit.class,
                            () -> plan.execute(db, new QueryCancellation(), limits), fixture.query);
                    assertEquals("最终候选及列表单元格", error.limit().constraint());
                    verify(db, times(1)).prepareStatement(anyString());
                    verifyNoInteractions(result);
                }
                verify(seed).close();
            }
        }
    }

    @Test void execute_configuredFinalBudgets_enforceIndependentExactBoundariesBeforeBackfill() throws Exception {
        var plan = compile("MATCH (a:person)-[:knows*0]->(b:person) RETURN count(*)");
        // 一条零跳候选：两个原生键绑定，路径/跳数/顶点身份和关系列表共7个单元格。
        for (int[] budget : List.of(new int[] { 2, 7 }, new int[] { 1, 7 }, new int[] { 2, 6 })) {
            var db = mock(Connection.class);
            var seed = mock(PreparedStatement.class);
            var result = mock(PreparedStatement.class);
            when(db.prepareStatement(anyString())).thenReturn(seed, result);
            var seedRows = rows(List.of(List.of("1")), 1);
            var resultRows = rows(List.of(List.of(1L)), 1);
            when(seed.executeQuery()).thenReturn(seedRows);
            when(result.executeQuery()).thenReturn(resultRows);
            var limits = new Query.ExecutionLimits(30, Query.MAX_ROW_BYTES, Query.MAX_RESULT_BYTES,
                    budget[0], budget[1]);
            if (budget[0] == 2 && budget[1] == 7) {
                assertEquals(List.of(List.of(1L)), plan.execute(db, new QueryCancellation(), limits));
                verify(db, times(2)).prepareStatement(anyString());
            } else {
                var error = assertThrows(Query.TraversalLimit.class,
                        () -> plan.execute(db, new QueryCancellation(), limits));
                assertEquals(budget[0] == 1 ? "最终 SQL 绑定值" : "最终候选及列表单元格",
                        error.limit().constraint());
                assertEquals(budget[0] == 1 ? 1 : 6, error.limit().maximum());
                verify(db, times(1)).prepareStatement(anyString());
                verifyNoInteractions(result);
            }
            verify(seed).close();
        }
    }

    @Test void execute_configuredBytesApplyToIntermediateState_andBatchTimeoutUsesConfig() throws Exception {
        var plan = compile("MATCH (a:person)-[:knows*0]->(b:person) RETURN count(*)");
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var seedRows = rows(List.of(List.of("a".repeat(40))), 1);
        when(db.prepareStatement(anyString())).thenReturn(seed);
        when(seed.executeQuery()).thenReturn(seedRows);
        // JDBC种子行在48字节内，随后包含类型/方向的Frontier状态超过同一上限。
        var error = assertThrows(Query.ResultLimit.class, () -> plan.execute(db, new QueryCancellation(),
                new Query.ExecutionLimits(1, 48, 1024)));
        assertEquals("ROW_BYTES", error.limit().constraint());
        assertEquals(48, error.limit().maximum());
        verify(seed).setQueryTimeout(1);
        verify(seedRows).close();
        verify(seed).close();
        verify(db).prepareStatement(anyString());
    }

    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private VariablePath compile(String query) throws Exception {
        return (VariablePath) Compiler.compile(schema(), query, Map.of(), 501).execution();
    }

    @Test
    void compile_rangesDirectionsAndProjection_preservePathAndRelationshipListContracts() throws Exception {
        String base = "MATCH p=(a:person {name:'marko'})-[r:knows*0..4 {weight:1}]->(b:person) "
                + "WHERE b.age >= 30 RETURN p,r,length(p) AS hops,b.name,count(DISTINCT r),count(DISTINCT p) ORDER BY hops";
        var plan = compile(base);
        assertEquals(0, plan.segments().getFirst().minHops());
        assertEquals(4, plan.segments().getFirst().maxHops());
        assertEquals("OUT", plan.segments().getFirst().direction());
        assertEquals(Map.of(0, VariablePath.ValueKind.PATH, 1, VariablePath.ValueKind.EDGES), plan.valueColumns());
        assertTrue(plan.result().sql().contains("COUNT(DISTINCT m.trail_0)"));
        assertTrue(plan.result().sql().contains("COUNT(DISTINCT m.path_id)"));
        assertFalse(plan.seeds().sql().contains("p_age"), "终点条件不能下推为中间节点过滤");
        assertEquals(List.of("marko"), plan.seeds().parameters());
        assertEquals(1, plan.segments().getFirst().relations().getFirst().filters().size());
        assertEquals(3, compile("MATCH p=(a:person)<-[r:knows*3]-(b:person) RETURN p").segments().getFirst().minHops());
        assertEquals("BOTH", compile("MATCH (a:person)-[:knows*..5]-(b:person) RETURN b").segments().getFirst().direction());
        assertTrue(Compiler.compile(schema(), "MATCH p=(a:person)-[:knows]->(b:person) RETURN length(p)")
                .sql().contains("CAST(1 AS INT)"));
        var original = schema();
        var vertices = new LinkedHashMap<>(original.vertices());
        var person = vertices.get("person");
        vertices.put("person", GraphFixtures.mapping("__ONTOGRAPH_MATCHES", person.id(), null, null, null, null, person.properties()));
        var collision = (VariablePath) Compiler.compile(new Schema(vertices, original.edges()),
                "MATCH p=(a:person)-[:knows*1]->(b:person) RETURN p", Map.of(), 501).execution();
        assertEquals("__ontograph_matches_", collision.matchTable());
    }

    @Test
    void compile_invalidOrUnsupportedSemantics_rejectBeforeOpeningConnection() throws Exception {
        for (String pattern : List.of("*", "*1..", "*5..2", "*-1..3", "*1..1.5", "*1..17", "*2147483648"))
            assertThrows(IllegalArgumentException.class, () -> compile("MATCH p=(a:person)-[:knows" + pattern + "]->(b:person) RETURN p"));
        for (String query : List.of(
                "MATCH p=(a:person)-[r:knows*1..3]->(b:person) WHERE r.weight > 0 RETURN p",
                "MATCH p=(a:person)-[r:knows*1..3 {missing:1}]->(b:person) RETURN p",
                "MATCH p=(a:person)-[r:knows*1..3]->(b:person) RETURN sum(r)",
                "MATCH (a:person)-[:knows*1..3]->(b:person) RETURN length(missing)"))
            assertThrows(IllegalArgumentException.class, () -> compile(query), query);
    }

    @Test
    void compile_seedPredicatesAndRawIds_arePushedWithoutLosingValueTypes() throws Exception {
        var plan = compile("MATCH (a:person)-[:knows*1..4]->(b:person) WHERE a.name='marko' AND b.age > 30 RETURN b.name");
        assertEquals(List.of("marko"), plan.seeds().parameters());
        var id = new java.math.BigInteger("9007199254740993");
        var neighbors = plan.neighbors(plan.expansions(plan.segments().getFirst(), "person").getFirst(), List.of(id));
        assertEquals(List.of(id), neighbors.parameters());
        assertTrue(neighbors.sql().contains("e.`source_id` IN (?)"));
        assertFalse(neighbors.sql().contains("CAST("));
        assertTrue(compile("MATCH (a:person)-[:knows*1..2]-(b:person) WHERE a.name='marko' OR b.name='josh' RETURN b")
                .seeds().parameters().isEmpty());
    }

    @Test
    void compile_mixedSegments_preservesFixedEdgeAndVariableListTypes() throws Exception {
        var plan = compile("MATCH p=(a:person {name:'marko'})-[r:knows*0..3]->(b:person)"
                + "-[e:created {weight:1}]->(c:software) WHERE e.weight > 0 RETURN p,r,e,b,c.name,length(p),count(DISTINCT r)");
        assertEquals(2, plan.segments().size());
        assertTrue(plan.segments().getFirst().variable());
        assertFalse(plan.segments().getLast().variable());
        assertEquals("software", plan.segments().getLast().to());
        assertTrue(plan.result().sql().contains(" = m.edge_1_0"));
        assertTrue(plan.result().sql().contains(" = m.node_2_0"));
        assertFalse(plan.result().sql().contains("e0.gid"));
        assertEquals(Map.of(0, VariablePath.ValueKind.PATH, 1, VariablePath.ValueKind.EDGES), plan.valueColumns());
        assertEquals(List.of("marko"), plan.seeds().parameters());
        var two = compile("MATCH p=(a:person)-[r:knows*0..2]->(b:person)-[s:knows*0..2]->(c:person) RETURN r,s,count(DISTINCT p)");
        assertTrue(two.result().sql().contains("m.trail_0"));
        assertTrue(two.result().sql().contains("m.trail_1"));
        assertThrows(IllegalArgumentException.class, () -> compile("MATCH p=(a:person)-[:knows*1..16]->(b:person)-[:created]->(c:software) RETURN p"));
        assertThrows(IllegalArgumentException.class, () -> compile("MATCH (a:person)-[:knows*1..2]->(b:person)<-[:created]-(c:software) RETURN c"));
        assertThrows(IllegalArgumentException.class, () -> compile("MATCH (a:person)-[r:knows*1..2]->(b:person)-[s:knows*1..2]->(c:person) RETURN sum(s.weight)"));
    }

    @Test
    void compile_typeAlternatives_allowIntermediateTypesAndDeduplicateRepeatedChoices() throws Exception {
        var plan = compile("MATCH p=(a:person)-[r:knows|created|:knows*0..3]-(b:software) RETURN p,r");
        var segment = plan.segments().getFirst();
        assertEquals(List.of("knows", "created"), segment.relations().stream().map(VariablePath.Relation::label).toList());
        var fromPerson = plan.expansions(segment, "person");
        assertEquals(3, fromPerson.size());
        assertEquals(List.of("person", "person", "software"), fromPerson.stream().map(VariablePath.Expansion::to).toList());
        var fromSoftware = plan.expansions(segment, "software");
        assertEquals(1, fromSoftware.size());
        assertTrue(fromSoftware.getFirst().reverse());
        assertEquals("person", fromSoftware.getFirst().to());
        assertThrows(IllegalArgumentException.class, () -> compile("MATCH (a:person)-[:knows|missing*1]->(b:software) RETURN b"));
        var original = schema();
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        for (int i = 0; i < 33; i++) edges.put("R" + i, original.edges().get("knows"));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(new Schema(original.vertices(), edges),
                "MATCH (a:person)-[:" + String.join("|", edges.keySet()) + "*1]->(b:person) RETURN b", Map.of(), 501));
        assertThrows(IllegalArgumentException.class, () -> Compiler.compile(new Schema(original.vertices(), edges),
                "MATCH (a)-[*1]->(b) RETURN b", Map.of(), 501));
    }

    @Test
    void compile_unlabeledPatterns_keepNativeSeedColumnsAndTypedCandidateJoins() throws Exception {
        var plan = compile("MATCH p=(a {name:'marko'})-[r*0..3]-(b) RETURN p,r,count(DISTINCT a),count(DISTINCT b)");
        assertEquals(List.of(List.of("person", "software"), List.of("person", "software")), plan.nodeTypes());
        assertNull(plan.segments().getFirst().to());
        assertEquals(2, plan.segments().getFirst().relations().size());
        assertTrue(plan.seeds().sql().startsWith("SELECT DISTINCT s.mapped_label,s.`obj_0`,s.`obj_1`"));
        assertEquals(List.of("marko"), plan.seeds().parameters());
        assertTrue(plan.result().sql().contains("m.node_0_0"));
        assertTrue(plan.result().sql().contains("m.node_0_1"));
        assertTrue(plan.result().sql().contains("MULTI_DISTINCT_COUNT(m.node_token_0)"));
        assertTrue(plan.result().sql().contains("MULTI_DISTINCT_COUNT(m.node_token_1)"));
        assertFalse(plan.result().sql().contains(".gid ="));
        var original = schema();
        var types = new LinkedHashMap<String, Schema.Mapping>();
        for (int i = 0; i < 1024; i++) types.put("V" + i, original.vertices().get("person"));
        var edge = GraphFixtures.mapping("knows", "edge_id", "V0", "V0", "source_id", "target_id", Map.of());
        var error = assertThrows(IllegalArgumentException.class, () -> Compiler.compile(new Schema(types, Map.of("R", edge)),
                "MATCH (a)-[:R*0]->(b) RETURN count(*)", Map.of(), 501));
        assertTrue(error.getMessage().contains("候选关系最多 2048 列"));
    }

    @Test
    void execute_unlabeledZeroPaths_preserveNativeIdsInCandidateBindings() throws Exception {
        var plan = compile("MATCH (a)-[*0]->(b) RETURN count(DISTINCT a)");
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var result = mock(PreparedStatement.class);
        var id = new java.math.BigInteger("9223372036854775808");
        var seedRows = rows(List.of(Arrays.asList("person", id, null), Arrays.asList("software", null, id.toString())), 3);
        var resultRows = rows(List.of(List.of(2L)), 1);
        when(db.prepareStatement(anyString())).thenReturn(seed, result);
        when(seed.executeQuery()).thenReturn(seedRows);
        when(result.executeQuery()).thenReturn(resultRows);
        assertEquals(List.of(List.of(2L)), plan.execute(db, new QueryCancellation()));
        // 与真实Doris已验证的LARGEINT精确十进制绑定保持一致，不能恢复Connector/J的BigInteger隐式转换。
        verify(result).setBigDecimal(1, new java.math.BigDecimal(id));
        verify(result).setBigDecimal(2, new java.math.BigDecimal(id));
        verify(result, never()).setObject(1, id);
        verify(result).setObject(3, id.toString());
        verify(result).setObject(4, id.toString());
        verify(db, times(2)).prepareStatement(anyString());
        verify(seed).close();
        verify(result).close();
    }

    @Test
    void execute_unlabeledSeedBudget_isGlobalAcrossTypes() throws Exception {
        var limits = new TraversalLimits(0, 1, 10, 10, 10, 2, 5000);
        var plan = (VariablePath) Compiler.compile(schema(), "MATCH (a)-[*0]->(b) RETURN count(*)", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var seedRows = rows(List.of(Arrays.asList("person", "1", null), Arrays.asList("software", null, "1")), 3);
        when(db.prepareStatement(anyString())).thenReturn(seed);
        when(seed.executeQuery()).thenReturn(seedRows);
        assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        verify(db, times(1)).prepareStatement(anyString());
        verify(seed).close();
    }

    @Test
    void execute_independentPatternSeeds_shareOneBudgetAndCloseBothStatements() throws Exception {
        var limits = new TraversalLimits(0, 1, 10, 10, 10, 2, 5000);
        var plan = (VariablePath) Compiler.compile(schema(),
                "MATCH (a:person)-[*0]->(b:person), (c:software) RETURN count(*)", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var first = mock(PreparedStatement.class);
        var second = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(first, second);
        var firstRows = rows(List.of(List.of("1")), 1);
        var secondRows = rows(List.of(List.of("2")), 1);
        when(first.executeQuery()).thenReturn(firstRows);
        when(second.executeQuery()).thenReturn(secondRows);
        assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        verify(db, times(2)).prepareStatement(anyString());
        verify(first).close();
        verify(second).close();
    }

    @Test
    void execute_sharedPatternStart_reusesBoundSeedWithOneGlobalBudget() throws Exception {
        var limits = new TraversalLimits(0, 1, 10, 10, 10, 2, 5000);
        var plan = (VariablePath) Compiler.compile(schema(),
                "MATCH p=(a:person)-[*0]->(b), q=(b)-[*0]->(c) RETURN count(p),count(q)", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var result = mock(PreparedStatement.class);
        var seeds = rows(List.of(List.of("1")), 1);
        var totals = rows(List.of(List.of(1L, 1L)), 2);
        when(db.prepareStatement(anyString())).thenReturn(seed, result);
        when(seed.executeQuery()).thenReturn(seeds);
        when(result.executeQuery()).thenReturn(totals);
        assertEquals(List.of(List.of(1L, 1L)), plan.execute(db, new QueryCancellation()));
        verify(db, times(2)).prepareStatement(anyString());
        for (int index = 1; index <= 4; index++) verify(result).setObject(index, "1");
        verify(seed).close();
        verify(result).close();
    }

    @Test
    void execute_cancelledOrLimitZero_doesNotTouchDatabase() throws Exception {
        var db = mock(Connection.class);
        var cancelled = new QueryCancellation();
        cancelled.cancel();
        var plan = compile("MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN p");
        assertThrows(QueryCancellation.Cancelled.class, () -> plan.execute(db, cancelled));
        assertTrue(compile("MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN p LIMIT 0")
                .execute(db, new QueryCancellation()).isEmpty());
        verifyNoInteractions(db);
    }

    @Test
    void execute_seedBudgetOrDeadline_failsWithoutReturningPartialSuccess() throws Exception {
        var limits = new TraversalLimits(4, 1, 10, 10, 10, 2, 100);
        var plan = (VariablePath) Compiler.compile(schema(), "MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN p", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        var seedRows = rows(List.of(List.of("a"), List.of("b")), 1);
        when(statement.executeQuery()).thenReturn(seedRows);
        assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        verify(statement).close();
        when(statement.executeQuery()).thenAnswer(invocation -> {
            Thread.sleep(150);
            return rows(List.of(), 1);
        });
        assertThrows(SQLTimeoutException.class, () -> plan.execute(db, new QueryCancellation()));
        verify(statement, times(2)).close();
    }

    @Test
    void execute_cancellationInNeighborStage_closesStatementsAndDoesNotRunFinalQuery() throws Exception {
        var plan = compile("MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN p");
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var neighbor = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(seed, neighbor);
        var seedRows = rows(List.of(List.of("a")), 1);
        when(seed.executeQuery()).thenReturn(seedRows);
        var cancellation = new QueryCancellation();
        when(neighbor.executeQuery()).thenAnswer(invocation -> {
            cancellation.cancel();
            throw new SQLException("已终止");
        });
        assertThrows(QueryCancellation.Cancelled.class, () -> plan.execute(db, cancellation));
        verify(db, times(2)).prepareStatement(anyString());
        verify(seed).close();
        verify(neighbor).close();
        verify(db, never()).close();
    }

    @Test
    void execute_stateOrFrontierBudget_failsBeforeExpansion() throws Exception {
        for (var limits : List.of(new TraversalLimits(4, 10, 10, 1, 10, 2, 5000),
                new TraversalLimits(4, 10, 1, 10, 10, 2, 5000))) {
            var plan = (VariablePath) Compiler.compile(schema(),
                    "MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN p", Map.of(), 501, limits).execution();
            var db = mock(Connection.class);
            var statement = mock(PreparedStatement.class);
            var seedRows = rows(List.of(List.of("a"), List.of("b")), 1);
            when(db.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeQuery()).thenReturn(seedRows);
            assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
            verify(db, times(1)).prepareStatement(anyString());
            verify(statement).close();
        }
    }

    @Test
    void execute_neighborBudget_failsBeforeFinalAggregation() throws Exception {
        var limits = new TraversalLimits(4, 10, 1, 10, 10, 2, 5000);
        var plan = (VariablePath) Compiler.compile(schema(),
                "MATCH p=(a:person)-[:knows*1..4]->(b:person) RETURN count(p)", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var neighbor = mock(PreparedStatement.class);
        var seedRows = rows(List.of(List.of("a")), 1);
        var neighborRows = rows(List.of(List.of("a", "b", "ab"), List.of("a", "c", "ac")), 3);
        when(db.prepareStatement(anyString())).thenReturn(seed, neighbor);
        when(seed.executeQuery()).thenReturn(seedRows);
        when(neighbor.executeQuery()).thenReturn(neighborRows);
        assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        verify(db, times(2)).prepareStatement(anyString());
        verify(seed).close();
        verify(neighbor).close();
    }

    @Test
    void execute_relationshipEndpointsChanged_rejectsListOnlyMaterialization() throws Exception {
        var plan = compile("MATCH (a:person)-[r:knows*1]->(b:person) RETURN r");
        var db = mock(Connection.class);
        var results = List.of(rows(List.of(List.of("a")), 1),
                rows(List.of(List.of("a", "b", "ab")), 3), rows(List.of(List.of(0)), 1),
                rows(List.of(List.of("knows", "ab", "a", "c", 1)), 5));
        var statements = new ArrayList<PreparedStatement>();
        for (var result : results) {
            var statement = mock(PreparedStatement.class);
            when(statement.executeQuery()).thenReturn(result);
            statements.add(statement);
        }
        var iterator = statements.iterator();
        when(db.prepareStatement(anyString())).thenAnswer(invocation -> iterator.next());
        var failure = assertThrows(SQLException.class, () -> plan.execute(db, new QueryCancellation()));
        assertTrue(failure.getMessage().contains("边端点发生变化"));
        verify(db, times(4)).prepareStatement(anyString());
        for (var statement : statements) verify(statement).close();
    }

    @Test
    void execute_cancelledInLaterSegment_closesCurrentStatementAndSkipsFinalSql() throws Exception {
        var plan = compile("MATCH p=(a:person)-[:knows*1]->(b:person)-[:created]->(c:software) RETURN p");
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var first = mock(PreparedStatement.class);
        var second = mock(PreparedStatement.class);
        var seedRows = rows(List.of(List.of("a")), 1);
        var neighborRows = rows(List.of(List.of("a", "b", "ab")), 3);
        when(db.prepareStatement(anyString())).thenReturn(seed, first, second);
        when(seed.executeQuery()).thenReturn(seedRows);
        when(first.executeQuery()).thenReturn(neighborRows);
        var cancellation = new QueryCancellation();
        when(second.executeQuery()).thenAnswer(invocation -> {
            cancellation.cancel();
            throw new SQLException("已终止");
        });
        assertThrows(QueryCancellation.Cancelled.class, () -> plan.execute(db, cancellation));
        verify(db, times(3)).prepareStatement(anyString());
        verify(seed).close();
        verify(first).close();
        verify(second).close();
    }

    @Test
    void execute_intermediateSegmentBudget_failsBeforeReadingNextSegment() throws Exception {
        var limits = new TraversalLimits(4, 10, 1, 10, 10, 2, 5000);
        var plan = (VariablePath) Compiler.compile(schema(),
                "MATCH p=(a:person)-[:knows*0..1]->(b:person)-[:created]->(c:software) RETURN count(p)", Map.of(), 501, limits).execution();
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var neighbor = mock(PreparedStatement.class);
        var seedRows = rows(List.of(List.of("a")), 1);
        var neighborRows = rows(List.of(List.of("a", "b", "ab")), 3);
        when(db.prepareStatement(anyString())).thenReturn(seed, neighbor);
        when(seed.executeQuery()).thenReturn(seedRows);
        when(neighbor.executeQuery()).thenReturn(neighborRows);
        var failure = assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        assertTrue(failure.getMessage().contains("段间路径前沿"));
        verify(db, times(2)).prepareStatement(anyString());
        verify(seed).close();
        verify(neighbor).close();
    }

    @Test
    void execute_wideCandidateRelation_rejectsTooManyFinalBindings() throws Exception {
        var query = new StringBuilder("MATCH p=(a:person)");
        for (int i = 0; i < 32; i++) query.append("-[:knows*0]->(n").append(i).append(":person)");
        var plan = compile(query + " RETURN count(p)");
        var db = mock(Connection.class);
        var seed = mock(PreparedStatement.class);
        var values = new ArrayList<List<Object>>();
        for (int i = 0; i < 1000; i++) values.add(List.of("v" + i));
        var seedRows = rows(values, 1);
        when(db.prepareStatement(anyString())).thenReturn(seed);
        when(seed.executeQuery()).thenReturn(seedRows);
        var failure = assertThrows(Query.TraversalLimit.class, () -> plan.execute(db, new QueryCancellation()));
        assertTrue(failure.getMessage().contains("最终 SQL 绑定值"));
        verify(db, times(1)).prepareStatement(anyString());
        verify(seed).close();
    }

    public static ResultSet rows(List<List<Object>> values, int width) throws Exception {
        var result = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(width);
        var iterator = values.iterator();
        var current = new java.util.concurrent.atomic.AtomicReference<List<Object>>();
        when(result.next()).thenAnswer(invocation -> {
            if (!iterator.hasNext()) return false;
            current.set(iterator.next());
            return true;
        });
        when(result.getObject(anyInt())).thenAnswer(invocation -> current.get().get(invocation.<Integer>getArgument(0) - 1));
        return result;
    }
}
