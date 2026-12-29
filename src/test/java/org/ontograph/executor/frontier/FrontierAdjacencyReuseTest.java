package org.ontograph.executor.frontier;

import org.ontograph.GraphFixtures;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 动态响应一跳读取，核对复用范围、路径多重性及护栏，不按SQL调用顺序预填结果。 */
class FrontierAdjacencyReuseTest {
    private record Edge(Object source, Object target, Object id, int weight) { }

    private static Schema schema(int types) {
        var vertices = Map.of("N", GraphFixtures.mapping("nodes", "id", null, null, null, null, Map.of("id", "id")));
        var relations = new LinkedHashMap<String, Schema.Mapping>();
        for (int index = 0; index < types; index++)
            relations.put(types == 1 ? "R" : "R" + index,
                    GraphFixtures.mapping("edges", "id", "N", "N", "src", "dst", Map.of("weight", "weight")));
        return new Schema(vertices, relations);
    }

    private static VariablePath compile(Schema schema, String text, Map<String, Object> parameters, TraversalLimits limits) {
        return (VariablePath) Compiler.compile(schema, text, parameters, 1000, limits).execution();
    }

    private static final class Fixture {
        final Connection db = mock(Connection.class);
        final List<List<Object>> neighborBindings = new ArrayList<>();
        final List<List<Object>> finalBindings = new ArrayList<>();

        Fixture(Object seed, List<Edge> edges) throws Exception {
            when(db.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                var statement = mock(PreparedStatement.class);
                var bindings = new TreeMap<Integer, Object>();
                doAnswer(binding -> {
                    bindings.put(binding.getArgument(0), binding.getArgument(1));
                    return null;
                }).when(statement).setObject(anyInt(), any());
                when(statement.executeQuery()).thenAnswer(ignored -> {
                    var values = new ArrayList<>(bindings.values());
                    if (sql.startsWith("WITH ")) {
                        finalBindings.add(values);
                        return VariablePathTest.rows(List.of(List.of(1L)), 1);
                    }
                    if (!sql.contains(" e JOIN ")) return VariablePathTest.rows(List.of(List.of(seed)), 1);
                    neighborBindings.add(values);
                    boolean reverse = sql.contains("WHERE e.`dst` IN ");
                    boolean filtered = sql.contains("AND e.`weight` = ?");
                    int weight = filtered ? ((Number) values.getLast()).intValue() : 0;
                    var sources = filtered ? values.subList(0, values.size() - 1) : values;
                    var rows = new LinkedHashSet<List<Object>>();
                    for (var edge : edges) {
                        Object source = reverse ? edge.target : edge.source;
                        Object target = reverse ? edge.source : edge.target;
                        if (sources.contains(source) && (!filtered || weight == edge.weight))
                            rows.add(List.of(source, target, edge.id));
                    }
                    return VariablePathTest.rows(new ArrayList<>(rows), 3);
                });
                return statement;
            });
        }
    }

    @Test
    void execute_cycleAndParallelEdges_reuseAdjacencyWithoutMergingTrailsOrRequests() throws Exception {
        var plan = compile(schema(1), "MATCH (a:N {id:0})-[:R*0..4]->(b:N) RETURN count(*)",
                Map.of(), TraversalLimits.DEFAULT);
        var fixture = new Fixture(0L, List.of(new Edge(0L, 1L, 10L, 1), new Edge(1L, 0L, 20L, 1),
                new Edge(0L, 1L, 30L, 1)));
        for (int request = 0; request < 2; request++) {
            plan.execute(fixture.db, new QueryCancellation());
            // 七条完整trail仍分别提交最终SQL：零跳1条，一/二/三跳各2条，四跳不能复用同一条边。
            assertEquals(7 * 2 + plan.result().parameters().size(), fixture.finalBindings.get(request).size());
            assertEquals((request + 1) * 2, fixture.neighborBindings.size());
        }
        assertEquals(List.of(List.of(0L), List.of(1L), List.of(0L), List.of(1L)), fixture.neighborBindings);
    }

    @Test
    void execute_sharedPatterns_reuseEmptyAdjacencyAndKeepSeparateMatchMultiplicity() throws Exception {
        var plan = compile(schema(1), "MATCH (a:N {id:0})-[:R*0..2]->(b:N) "
                + "MATCH (a)-[:R*0..2]->(c:N) RETURN count(*)", Map.of(), TraversalLimits.DEFAULT);
        var fixture = new Fixture(0L, List.of(new Edge(0L, 1L, 10L, 1)));
        plan.execute(fixture.db, new QueryCancellation());
        assertEquals(List.of(List.of(0L), List.of(1L)), fixture.neighborBindings);
        // 两个独立MATCH各有零/一跳两个选择，保留四组模式组合及四个边界键。
        assertEquals(4 * 4 + plan.result().parameters().size(), fixture.finalBindings.getFirst().size());
    }

    @Test
    void execute_differentFiltersAndDirections_doNotShareWrongNeighborhood() throws Exception {
        var cases = List.of(
                "MATCH (a:N {id:0})-[:R*1 {weight:1}]->(b:N) "
                        + "MATCH (a)-[:R*1 {weight:2}]->(c:N) RETURN count(*)",
                "MATCH (a:N {id:0})-[:R*1]->(b:N) "
                        + "MATCH (a)<-[:R*1]-(c:N) RETURN count(*)");
        for (int index = 0; index < cases.size(); index++) {
            var plan = compile(schema(1), cases.get(index), Map.of(), TraversalLimits.DEFAULT);
            var fixture = new Fixture(0L, List.of(new Edge(0L, 1L, 10L, 1),
                    index == 0 ? new Edge(0L, 2L, 20L, 2) : new Edge(2L, 0L, 20L, 2)));
            plan.execute(fixture.db, new QueryCancellation());
            assertEquals(2, fixture.neighborBindings.size());
            assertEquals(List.of(0L, 1L, 0L, 2L), fixture.finalBindings.getFirst().subList(0, 4));
        }
    }

    @Test
    void execute_cacheHit_stillCountsTowardLayerNeighborLimit() throws Exception {
        var limits = new TraversalLimits(4, 10, 2, 100, 100, 128, 5000);
        var plan = compile(schema(1), "MATCH (a:N {id:0})-[:R*1..3]->(b:N) RETURN count(*)", Map.of(), limits);
        var fixture = new Fixture(0L, List.of(new Edge(0L, 0L, 10L, 1), new Edge(0L, 1L, 20L, 1),
                new Edge(1L, 2L, 30L, 1), new Edge(1L, 3L, 40L, 1)));
        var error = assertThrows(Query.TraversalLimit.class, () -> plan.execute(fixture.db, new QueryCancellation()));
        assertEquals("单层邻接记录", error.limit().constraint());
        assertEquals(List.of(List.of(0L), List.of(1L)), fixture.neighborBindings);
        assertTrue(fixture.finalBindings.isEmpty());
    }

    @Test
    void execute_cacheItemCap_limitsEmptyDomainsWithoutRejectingQuery() throws Exception {
        String relations = String.join("|", java.util.stream.IntStream.range(0, 12).mapToObj(i -> "R" + i).toList());
        String text = "MATCH (a:N {id:0})-[:" + relations + "*0..1]->(b:N) "
                + "MATCH (a)-[:" + relations + "*0..1]->(c:N) RETURN count(*)";
        var limits = new TraversalLimits(4, 10, 100, 8, 100, 128, 5000);
        var plan = compile(schema(12), text, Map.of(), limits);
        var fixture = new Fixture(0L, List.of());
        // 路径只生成两个根状态，但十二个空邻接域已超过八项缓存护栏，第二模式应重新读取。
        plan.execute(fixture.db, new QueryCancellation());
        assertEquals(24, fixture.neighborBindings.size());
        assertEquals(List.of(0L, 0L, 0L, 0L), fixture.finalBindings.getFirst().subList(0, 4));
    }

    @Test
    void execute_cacheCapacityExhausted_fallsBackWithoutFailingQuery() throws Exception {
        String id = "key".repeat(70);
        String relations = String.join("|", java.util.stream.IntStream.range(0, 32).mapToObj(i -> "R" + i).toList());
        String text = "MATCH (a:N {id:$id})-[:" + relations + "*0..1]->(b:N) "
                + "MATCH (a)-[:" + relations + "*0..1]->(c:N) RETURN count(*)";
        var plan = compile(schema(32), text, Map.of("id", id), TraversalLimits.DEFAULT);
        var fixture = new Fixture(id, List.of());
        // 32个关系类型的空邻接键超过4KiB缓存，但原路径/边界及结果各自仍在同一预算内。
        plan.execute(fixture.db, new QueryCancellation(), new Query.ExecutionLimits(30, 2048, 4096));
        assertEquals(64, fixture.neighborBindings.size());
        assertEquals(List.of(id, id, id, id), fixture.finalBindings.getFirst().subList(0, 4));
    }
}
