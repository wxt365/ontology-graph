package org.ontograph.executor.analysis;

import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.model.GraphValue;

import static org.junit.jupiter.api.Assertions.*;

class DependencyAnalysisTest {
    private AnalysisScope scope() {
        return new AnalysisScope(new QueryCancellation(), System.nanoTime() + 10_000_000_000L, LocalAnalysisLimits.DEFAULT);
    }

    private GraphValue.Edge edge(int id, int a, int b) {
        return new GraphValue.Edge("e" + id, "" + id, "R", "v" + a, "v" + b, Map.of());
    }

    private Map<String, GraphValue.Vertex> vertices(int n) {
        var result = new HashMap<String, GraphValue.Vertex>();
        for (int i = 0; i < n; i++) result.put("v" + i, new GraphValue.Vertex("v" + i, "" + i, List.of("P"), Map.of()));
        return result;
    }

    @Test
    void analyze_randomGraphs_matchIndependentTransitiveClosureAndValidateEveryWitness() throws Exception {
        var random = new Random(304);
        for (int test = 0; test < 250; test++) {
            int n = 1 + random.nextInt(18);
            var reach = new boolean[n][n];
            var edges = new ArrayList<GraphValue.Edge>();
            for (int a = 0; a < n; a++) for (int b = 0; b < n; b++) {
                if (random.nextInt(15) == 0) {
                    reach[a][b] = true;
                    edges.add(edge(edges.size(), a, b));
                    if (random.nextBoolean()) edges.add(edge(edges.size(), a, b));
                }
            }
            // 独立参考使用传递闭包，不复制被测Kahn/DFS。
            for (int k = 0; k < n; k++) for (int a = 0; a < n; a++) for (int b = 0; b < n; b++)
                reach[a][b] |= reach[a][k] && reach[k][b];
            boolean cyclic = false;
            for (int i = 0; i < n; i++) cyclic |= reach[i][i];
            var result = DependencyAnalysis.analyze(vertices(n), edges, "mapping", scope());
            assertEquals(cyclic, result.hasCycle(), "case=" + test);
            if (cyclic) {
                assertNull(result.topologicalOrder());
                var path = result.cycle();
                assertEquals(path.vertices().getFirst(), path.vertices().getLast());
                assertFalse(path.edges().isEmpty());
                for (int i = 0; i < path.edges().size(); i++) {
                    var edge = path.edges().get(i);
                    assertTrue(edges.contains(edge));
                    assertEquals(path.vertices().get(i).elementId(), edge.source());
                    assertEquals(path.vertices().get(i + 1).elementId(), edge.target());
                }
            } else {
                assertNull(result.cycle());
                assertEquals(vertices(n).keySet(), new HashSet<>(result.topologicalOrder()));
                for (var edge : edges)
                    assertTrue(result.topologicalOrder().indexOf(edge.source()) < result.topologicalOrder().indexOf(edge.target()));
            }
            Collections.shuffle(edges, random);
            assertEquals(result, DependencyAnalysis.analyze(vertices(n), edges, "mapping", scope()));
        }
    }

    @Test
    void analyze_deepChainAndDisconnectedCycle_doNotUseRecursion() throws Exception {
        var edges = new ArrayList<GraphValue.Edge>();
        for (int i = 1; i < 20000; i++) edges.add(edge(i, i - 1, i));
        var vertices = vertices(20002);
        assertEquals(20002, DependencyAnalysis.analyze(vertices, edges, "m", scope()).topologicalOrder().size());
        edges.add(edge(20000, 20000, 20001)); edges.add(edge(20001, 20001, 20000));
        assertEquals(2, DependencyAnalysis.analyze(vertices, edges, "m", scope()).cycle().edges().size());
        edges.add(edge(20002, 19999, 0));
        assertTrue(DependencyAnalysis.analyze(vertices, edges, "m", scope()).hasCycle());
    }

    @Test
    void analyze_expiredAndCancelledInputs_failBeforeCpuWork() {
        var expired = new AnalysisScope(new QueryCancellation(), System.nanoTime() - 1, LocalAnalysisLimits.DEFAULT);
        assertThrows(Query.ExecutionTimeout.class, () -> DependencyAnalysis.analyze(vertices(3), List.of(), "m", expired));
        var cancelled = scope(); cancelled.cancellation().cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> DependencyAnalysis.analyze(vertices(3), List.of(), "m", cancelled));
    }
}
