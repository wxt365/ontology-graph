package org.ontograph.executor.frontier;

import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.ontograph.executor.frontier.VariablePathTest.rows;

class ShortestPathTest {
    @Test void execute_configuredBytesApplyToVisitedState_andSqlTimeoutIsCapped() throws Exception {
        var small = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(3L)));
        var error = assertThrows(Query.ResultLimit.class, () -> compile(query("length(p)")).execute(small.db,
                new QueryCancellation(), new Query.ExecutionLimits(1, 8, 64)));
        assertEquals("ROW_BYTES", error.limit().constraint());
        assertEquals(8, error.limit().maximum());
        small.closed(2);
        var valid = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(3L)),
                reply(3, List.of(1L, 2L, 7L)), reply(3, List.of(2L, 3L, 8L)));
        assertEquals(List.of(List.of(2)), compile(query("length(p)")).execute(valid.db,
                new QueryCancellation(), new Query.ExecutionLimits(1, 512, 4096)));
        for (var statement : valid.statements) verify(statement).setQueryTimeout(1);
        valid.closed(4);
    }

    private Schema schema() throws Exception {
        return Schema.load(Path.of("examples/modern/schema.json"));
    }

    private String query(String returns) {
        return "MATCH (a:person {name:'a'}), (b:person {name:'b'}), p=shortestPath((a)-[:knows*..4]->(b)) RETURN " + returns;
    }

    private ShortestPath compile(String query) throws Exception {
        return compile(query, ShortestPathLimits.DEFAULT);
    }

    private ShortestPath compile(String query, ShortestPathLimits limits) throws Exception {
        return (ShortestPath) Compiler.compile(schema(), query, Map.of(), 501, TraversalLimits.DEFAULT, limits).execution();
    }

    private record Reply(int width, List<List<Object>> values) {
    }

    private static Reply reply(int width, List<Object>... values) {
        return new Reply(width, List.of(values));
    }

    private static final class Jdbc {
        final Connection db = mock(Connection.class);
        final List<PreparedStatement> statements = new ArrayList<>();
        final List<ResultSet> results = new ArrayList<>();

        Jdbc(Reply... replies) throws Exception {
            for (var reply : replies) {
                var statement = mock(PreparedStatement.class);
                var result = rows(reply.values, reply.width);
                when(statement.executeQuery()).thenReturn(result);
                statements.add(statement);
                results.add(result);
            }
            var pending = new ArrayDeque<>(statements);
            when(db.prepareStatement(anyString())).thenAnswer(invocation -> {
                assertFalse(pending.isEmpty(), "执行了未计划的 SQL: " + invocation.getArgument(0));
                return pending.removeFirst();
            });
        }

        void closed(int count) throws Exception {
            verify(db, times(count)).prepareStatement(anyString());
            for (int index = 0; index < count; index++) {
                verify(statements.get(index)).close();
                verify(results.get(index)).close();
            }
        }
    }

    @Test
    void compile_shortestProjectionAndTypes_validateReferencesAndKeepAliases() throws Exception {
        var result = Compiler.compile(schema(), "MATCH (a:person {name:'a'}), (b:software {name:'app'}), "
                + "p=shortestPath((a)-[:knows|created|:knows*..5 {weight:1}]->(b)) RETURN p AS route,length(p) AS hops,nodes(p),relationships(p),a,b,a.name,b.lang", Map.of(), 501);
        var plan = (ShortestPath) result.execution();
        assertEquals(List.of("knows", "created"), plan.relations().stream().map(VariablePath.Relation::label).toList());
        assertEquals("person", plan.startLabel());
        assertEquals("software", plan.finishLabel());
        assertEquals(5, plan.maxHops());
        assertEquals(List.of("route", "hops", "nodes(p)", "relationships(p)", "a", "b", "a.name", "b.lang"), result.columns());
        assertEquals(8, plan.projections().size());
        assertEquals(1, plan.relations().getFirst().filters().size());
        for (String invalid : List.of(query("nodes(a)"), query("relationships(b)"), query("z"), query("p.name"), query("a.missing"),
                query("CASE p IS NULL WHEN true THEN 0 ELSE length(p) END"), query("p").replace("(a)-", "(b)-")))
            assertThrows(IllegalArgumentException.class, () -> compile(invalid), invalid);
    }

    @Test
    void limits_invalidBounds_rejectAndKeepDefaultDistanceBudget() {
        for (int[] values : List.of(new int[]{0, 1, 512, 5000}, new int[]{1000001, 1, 512, 5000}, new int[]{1, 0, 512, 5000},
                new int[]{1, 1000001, 512, 5000}, new int[]{1, 1, 0, 5000}, new int[]{1, 1, 513, 5000}, new int[]{1, 1, 1, 99}, new int[]{1, 1, 1, 60001}))
            assertThrows(IllegalArgumentException.class, () -> new ShortestPathLimits(values[0], values[1], values[2], values[3]));
        assertEquals(100000, ShortestPathLimits.DEFAULT.maxVisited());
        assertEquals(5000, ShortestPathLimits.DEFAULT.timeoutMs());
    }

    @Test
    void execute_distanceOnly_tracksTypedVisitedVerticesWithoutLoadingProperties() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(3L)),
                reply(3, List.of(1L, 1L, 9L), List.of(1L, 2L, 7L)), reply(3, List.of(2L, 1L, 7L), List.of(2L, 3L, 8L)));
        assertEquals(List.of(List.of(2)), compile(query("length(p)")).execute(jdbc.db));
        jdbc.closed(4);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc.db, times(4)).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().get(2).contains("MIN_BY(e.`edge_id`,e.`source_id`)"));
        assertFalse(sql.getAllValues().get(2).contains("UNION"));
    }

    @Test
    void execute_typedPath_keepsLargeEdgeIdsAndAllProjectionShapes() throws Exception {
        var edge = new BigInteger("9223372036854775810");
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of("1")), reply(3, List.of(1L, "1", edge)),
                reply(4, List.of("person", 1L, "a", 30)), reply(4, List.of("software", "1", "app", "java")),
                reply(5, List.of("created", edge, 1L, "1", 0.5)));
        String query = "MATCH (a:person {name:'a'}), (b:software {name:'app'}), p=shortestPath((a)-[:created*]->(b)) "
                + "RETURN p,length(p),nodes(p),relationships(p),a.name,b.lang";
        var row = compile(query).execute(jdbc.db).getFirst();
        var path = (GraphValue.Path) row.getFirst();
        assertEquals(1, row.get(1));
        assertEquals(path.vertices(), row.get(2));
        assertEquals(path.edges(), row.get(3));
        assertEquals("a", row.get(4));
        assertEquals("java", row.get(5));
        assertNotEquals(path.vertices().getFirst().elementId(), path.vertices().getLast().elementId());
        assertEquals(edge.toString(), path.edges().getFirst().id());
        verify(jdbc.statements.get(2)).setObject(1, 1L);
        verify(jdbc.statements.get(5)).setBigDecimal(1, new java.math.BigDecimal(edge));
        jdbc.closed(6);
    }

    @Test
    void execute_zeroPathAndUnreachableCase_preserveExistingDistanceConvention() throws Exception {
        var zero = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(BigInteger.ONE)), reply(4, List.of("person", 1L, "a", 20)));
        var row = compile(query("p,length(p),nodes(p),relationships(p),a,b").replace("*..4", "*..0")).execute(zero.db).getFirst();
        assertEquals(0, row.get(1));
        assertEquals(1, ((List<?>) row.get(2)).size());
        assertTrue(((List<?>) row.get(3)).isEmpty());
        assertEquals(row.get(4), row.get(5));
        zero.closed(3);
        var unreachable = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(9L)), reply(3));
        String legacy = "p,length(p),nodes(p),relationships(p),CASE p IS NULL WHEN true THEN -1 ELSE length(p) END";
        assertEquals(List.of(Arrays.asList(null, null, null, null, -1)), compile(query(legacy)).execute(unreachable.db));
        unreachable.closed(3);
        var ordinary = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(9L)), reply(3));
        assertTrue(compile(query("p")).execute(ordinary.db).isEmpty());
        ordinary.closed(3);
    }

    @Test
    void execute_endpointPropertyOnly_doesNotReadUnrequestedAttributes() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)), reply(3, List.of("person", 1L, "a")));
        assertEquals(List.of(List.of("a")), compile(query("a.name")).execute(jdbc.db));
        jdbc.closed(4);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc.db, times(4)).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().getLast().contains("`full_name`"));
        assertFalse(sql.getAllValues().getLast().contains("`age`"));
    }

    @Test
    void execute_relationshipsAndEndpointObject_onlyReadsOtherPathVertexIds() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(3L)), reply(3, List.of(1L, 2L, 7L)), reply(3, List.of(2L, 3L, 8L)),
                reply(4, List.of("person", 1L, "a", 20)), reply(2, List.of("person", 2L), List.of("person", 3L)),
                reply(5, List.of("knows", 7L, 1L, 2L, 1), List.of("knows", 8L, 2L, 3L, 2)));
        var row = compile(query("relationships(p),a")).execute(jdbc.db).getFirst();
        assertEquals(2, ((List<?>) row.getFirst()).size());
        assertEquals("a", ((GraphValue.Vertex) row.get(1)).properties().get("name"));
        jdbc.closed(7);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc.db, times(7)).prepareStatement(sql.capture());
        assertFalse(sql.getAllValues().get(5).contains("`age`"));
        assertFalse(sql.getAllValues().get(5).contains("`full_name`"));
    }

    @Test
    void execute_endpointSelections_doNotLoadAnotherEndpointsUnrequestedProperties() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)),
                reply(3, List.of("person", 1L, "a")), reply(4, List.of("person", 2L, "b", 30)));
        var row = compile(query("a.name,b")).execute(jdbc.db).getFirst();
        assertEquals("a", row.getFirst());
        assertEquals(30, ((GraphValue.Vertex) row.get(1)).properties().get("age"));
        jdbc.closed(5);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc.db, times(5)).prepareStatement(sql.capture());
        assertFalse(sql.getAllValues().get(3).contains("`age`"));
        assertTrue(sql.getAllValues().get(4).contains("`age`"));
    }

    @Test
    void execute_visitedAndNeighborLimits_failBeforeReturningAHit() throws Exception {
        for (var limit : List.of(new ShortestPathLimits(2, 10, 512, 5000), new ShortestPathLimits(10, 1, 512, 5000))) {
            var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(3L)), reply(3, List.of(1L, 2L, 7L), List.of(1L, 3L, 8L)));
            assertThrows(Query.TraversalLimit.class, () -> compile(query("p"), limit).execute(jdbc.db));
            jdbc.closed(3);
        }
    }

    @Test
    void execute_missingOrChangedElements_neverReturnsAnInvalidPath() throws Exception {
        var missing = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)),
                reply(4, List.of("person", 1L, "a", 20)), reply(5, List.of("knows", 7L, 1L, 2L, 1)));
        assertTrue(assertThrows(SQLException.class, () -> compile(query("p")).execute(missing.db)).getMessage().contains("已不存在"));
        missing.closed(5);
        var changed = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)),
                reply(4, List.of("person", 1L, "a", 20), List.of("person", 2L, "b", 30)), reply(5, List.of("knows", 7L, 1L, 9L, 1)));
        assertTrue(assertThrows(SQLException.class, () -> compile(query("p")).execute(changed.db)).getMessage().contains("端点发生变化"));
        changed.closed(5);
    }

    @Test
    void execute_oversizedGraphResult_failsBeforePropertyQueriesWhileDistanceRemainsUsable() throws Exception {
        String from = "x".repeat(120000), to = "y".repeat(120000), edge = "z".repeat(120000);
        var path = new Jdbc(reply(1, List.of(from)), reply(1, List.of(to)), reply(3, List.of(from, to, edge)));
        assertThrows(Query.ResultLimit.class, () -> compile(query("p")).execute(path.db));
        path.closed(3);
        // 提高配置后，路径的提前检查、SQL读取和属性回填均不得退回旧的512 KiB上限。
        var raised = new Jdbc(reply(1, List.of(from)), reply(1, List.of(to)), reply(3, List.of(from, to, edge)),
                reply(4, List.of("person", from, "a", 20), List.of("person", to, "b", 30)),
                reply(5, List.of("knows", edge, from, to, 1)));
        var rows = compile(query("p")).execute(raised.db, new QueryCancellation(),
                new Query.ExecutionLimits(30, 4 * 1024 * 1024, 16 * 1024 * 1024));
        assertEquals(1, ((GraphValue.Path) rows.getFirst().getFirst()).edges().size());
        raised.closed(5);
        var distance = new Jdbc(reply(1, List.of(from)), reply(1, List.of(to)), reply(3, List.of(from, to, edge)));
        assertEquals(List.of(List.of(1)), compile(query("length(p)")).execute(distance.db));
        distance.closed(3);
    }

    @Test
    void execute_cancelledSearch_closesStatementsAndSkipsPropertyQueries() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)));
        var cancellation = new QueryCancellation();
        when(jdbc.statements.get(2).executeQuery()).thenAnswer(invocation -> {
            cancellation.cancel();
            return jdbc.results.get(2);
        });
        assertThrows(QueryCancellation.Cancelled.class, () -> compile(query("p")).execute(jdbc.db, cancellation));
        jdbc.closed(3);
        var inactive = new QueryCancellation();
        inactive.cancel();
        var db = mock(Connection.class);
        assertThrows(QueryCancellation.Cancelled.class, () -> compile(query("p")).execute(db, inactive));
        verifyNoInteractions(db);
    }

    @Test
    void execute_deadlineCoversPropertyLoading_andClosesItsStatement() throws Exception {
        var jdbc = new Jdbc(reply(1, List.of(1L)), reply(1, List.of(2L)), reply(3, List.of(1L, 2L, 7L)),
                reply(4, List.of("person", 1L, "a", 20), List.of("person", 2L, "b", 30)));
        var entered = new AtomicBoolean();
        when(jdbc.statements.get(3).executeQuery()).thenAnswer(invocation -> {
            entered.set(true);
            Thread.sleep(1100);
            return jdbc.results.get(3);
        });
        assertThrows(SQLTimeoutException.class, () -> compile(query("p"), new ShortestPathLimits(100, 100, 512, 1000)).execute(jdbc.db));
        assertTrue(entered.get());
        jdbc.closed(4);
    }
}
