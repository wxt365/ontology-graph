package org.ontograph.executor.frontier;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.WeightedShortestPathProcedure.Direction;

class WeightedShortestPathTest {
    private static WeightedShortestPath graph(WeightedShortestPathLimits limits) {
        return new WeightedShortestPath(new QueryCancellation(), Query.ExecutionLimits.DEFAULT, limits, Long.MAX_VALUE);
    }

    private static GraphValue.Vertex vertex(String id) {
        return new GraphValue.Vertex(id, id, List.of("P"), Map.of());
    }

    private static GraphValue.Edge edge(String id, String from, String to) {
        return new GraphValue.Edge(id, id, "R", from, to, Map.of());
    }

    @Test
    void allPairs_matchIndependentFloydWarshallOnDirectedMultigraphs() throws Exception {
        var random = new Random(317);
        for (int round = 0; round < 30; round++) {
            int size = 8, infinity = 1000000;
            var distance = new int[size][size];
            var input = graph(WeightedShortestPathLimits.DEFAULT);
            for (int i = 0; i < size; i++) {
                input.addVertex(vertex("v" + i));
                Arrays.fill(distance[i], infinity);
                distance[i][i] = 0;
            }
            for (int i = 0; i < 18; i++) {
                int a = random.nextInt(size), b = random.nextInt(size), cost = random.nextInt(9);
                input.addEdge(edge("e" + i, "v" + a, "v" + b), BigDecimal.valueOf(cost, 2));
                distance[a][b] = Math.min(distance[a][b], cost);
            }
            // 参考算法用整数分逐个引入中间点，独立于被测优先队列和精确小数加法。
            for (int k = 0; k < size; k++)
                for (int i = 0; i < size; i++)
                    for (int j = 0; j < size; j++)
                        distance[i][j] = Math.min(distance[i][j], distance[i][k] + distance[k][j]);
            for (int i = 0; i < size; i++) {
                for (int j = 0; j < size; j++) {
                    var answer = input.search("v" + i, "v" + j, Direction.OUT);
                    if (distance[i][j] == infinity) assertNull(answer);
                    else {
                        assertEquals(0, answer.cost().compareTo(BigDecimal.valueOf(distance[i][j], 2)));
                        assertEquals(vertex("v" + i), answer.path().vertices().getFirst());
                        assertEquals(vertex("v" + j), answer.path().vertices().getLast());
                        assertEquals(answer.cost(), input.search("v" + j, "v" + i, Direction.IN).cost());
                    }
                }
            }
        }
    }

    @Test
    void parallelAndZeroCycle_reversePreservesRealDirectionAndExactSum() throws Exception {
        var large = new BigDecimal("170141183460469231731687303715884105727");
        for (var order : List.of(List.of("b", "a"), List.of("a", "b"))) {
            var input = graph(WeightedShortestPathLimits.DEFAULT);
            for (String id : List.of("p", "q", "r")) input.addVertex(vertex(id));
            for (String id : order) input.addEdge(edge(id, "p", "q"), large);
            input.addEdge(edge("loop", "q", "q"), BigDecimal.ZERO);
            input.addEdge(edge("c", "q", "r"), large);
            var path = input.search("r", "p", Direction.BOTH);
            assertEquals(large.add(large), path.cost());
            assertEquals(edge("a", "p", "q"), path.path().edges().getLast());
            assertThrows(SQLException.class, () -> input.addEdge(edge("a", "q", "p"), large));
            assertThrows(SQLException.class, () -> input.addEdge(edge("d", "p", "q"), large.negate()));
        }
    }

    @Test
    void limitsCancellationAndDeadline_abortWithoutPartialResults() throws Exception {
        var small = graph(new WeightedShortestPathLimits(1, 1, 1, 1, 500));
        small.addVertex(vertex("a"));
        assertThrows(Query.ResultLimit.class, () -> small.addVertex(vertex("b")));
        small.addEdge(edge("1", "a", "b"), BigDecimal.ONE);
        assertThrows(Query.ResultLimit.class, () -> small.addEdge(edge("2", "a", "c"), BigDecimal.ONE));
        for (int queue : List.of(1, 2)) {
            var input = graph(new WeightedShortestPathLimits(5, 5, queue, 1, 500));
            for (String id : List.of("a", "b", "c")) input.addVertex(vertex(id));
            input.addEdge(edge("1", "a", "b"), BigDecimal.valueOf(9));
            input.addEdge(edge("2", queue == 1 ? "a" : "b", "c"), BigDecimal.ONE);
            var failure = assertThrows(Query.ResultLimit.class, () -> input.search("a", "c", Direction.OUT));
            assertTrue(failure.getMessage().contains(queue == 1 ? "QUEUE_ENTRIES" : "COST_DIGITS"));
        }
        var stop = new QueryCancellation();
        var limited = new WeightedShortestPath(stop, new Query.ExecutionLimits(1, 10, 10),
                WeightedShortestPathLimits.DEFAULT, Long.MAX_VALUE);
        assertThrows(Query.ResultLimit.class, () -> limited.addVertex(vertex("long-vertex")));
        var expired = new WeightedShortestPath(stop, Query.ExecutionLimits.DEFAULT,
                WeightedShortestPathLimits.DEFAULT, System.nanoTime() - 1);
        assertThrows(Query.ExecutionTimeout.class, () -> expired.search("a", "a", Direction.OUT));
        stop.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> limited.search("a", "b", Direction.OUT));
    }
}
