package org.ontograph.analysis;

import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;

import static org.junit.jupiter.api.Assertions.*;

class WccEngineTest {
    private AnalysisRun run() { return new AnalysisRun(AnalysisProperties.DEFAULT, new QueryCancellation(), ignored -> {}); }

    @Test
    void compute_randomDirectedGraphs_matchIndependentUndirectedBfsAndIgnoreLoadingOrder() throws Exception {
        var random = new Random(314159);
        for (int round = 0; round < 250; round++) {
            int n = random.nextInt(40);
            var adjacency = new ArrayList<Set<Integer>>();
            var edges = new ArrayList<int[]>();
            for (int i = 0; i < n; i++) adjacency.add(new HashSet<>());
            for (int i = 0; i < n * 2; i++) {
                int a = random.nextInt(n), b = random.nextInt(n);
                adjacency.get(a).add(b); adjacency.get(b).add(a); edges.add(new int[]{i, a, b});
            }
            var expected = new HashSet<Set<String>>();
            var visited = new HashSet<Integer>();
            for (int i = 0; i < n; i++) {
                if (!visited.add(i)) continue;
                var members = new TreeSet<String>();
                var queue = new ArrayDeque<Integer>(); queue.add(i);
                while (!queue.isEmpty()) {
                    int current = queue.remove(); members.add("v" + current);
                    for (int neighbor : adjacency.get(current)) if (visited.add(neighbor)) queue.add(neighbor);
                }
                expected.add(members);
            }
            WccEngine.Result previous = null;
            for (int permutation = 0; permutation < 4; permutation++) {
                var engine = new WccEngine(run());
                var vertices = new ArrayList<Integer>();
                for (int i = 0; i < n; i++) vertices.add(i);
                Collections.shuffle(vertices, random); Collections.shuffle(edges, random);
                for (int i : vertices) { engine.vertex("v" + i); engine.vertex("v" + i); }
                for (var edge : edges) {
                    engine.edge("e" + edge[0], "v" + edge[1], "v" + edge[2]);
                    engine.edge("e" + edge[0], "v" + edge[1], "v" + edge[2]);
                }
                var result = engine.compute("mapping");
                var actual = new HashMap<String, Set<String>>();
                for (var row : result.rows()) actual.computeIfAbsent(row.componentId(), ignored -> new TreeSet<>()).add(row.elementId());
                assertEquals(expected, new HashSet<>(actual.values()), "round=" + round);
                assertEquals(expected.size(), result.components());
                for (var row : result.rows()) {
                    assertEquals(actual.get(row.componentId()).size(), row.componentSize());
                    assertEquals(new TreeSet<>(actual.get(row.componentId())).getFirst(), row.componentId());
                }
                if (previous != null) assertEquals(previous, result);
                previous = result;
            }
        }
    }

    @Test
    void compute_chainStarIsolatedVerticesAndCrossIdentityKeepCompleteComponents() throws Exception {
        var engine = new WccEngine(run());
        for (int i = 0; i < 10000; i++) engine.vertex("P:" + i);
        engine.vertex("S:0");
        for (int i = 1; i < 5000; i++) engine.edge("chain" + i, "P:" + (i - 1), "P:" + i);
        for (int i = 5001; i < 9999; i++) engine.edge("star" + i, "P:5000", "P:" + i);
        engine.edge("loop", "P:9999", "P:9999");
        var result = engine.compute("m");
        assertEquals(4, result.components()); assertEquals(10001, result.rows().size());
        assertTrue(result.rows().stream().anyMatch(row -> row.elementId().equals("S:0") && row.componentSize() == 1));
        assertThrows(AnalysisFailure.class, () -> engine.edge("new", "P:0", "missing"));
        assertThrows(AnalysisFailure.class, () -> engine.edge("chain1", "P:1", "P:0"));
    }

    @Test
    void compute_limitsTimeoutAndCancel_neverReturnPartialSuccess() throws Exception {
        var base = AnalysisProperties.DEFAULT;
        var small = new AnalysisProperties("", 1, 0, 1, 1, 1, base.maxWorkBytes(), base.maxResultBytes(), base.maxDiskBytes(),
                base.maxRowBytes(), 100, 1, 1000, 100, 10);
        var run = new AnalysisRun(small, new QueryCancellation(), ignored -> {});
        var engine = new WccEngine(run); engine.vertex("a");
        assertThrows(AnalysisFailure.class, () -> engine.vertex("b"));
        var edgeEngine = new WccEngine(new AnalysisRun(small, new QueryCancellation(), ignored -> {}));
        edgeEngine.vertex("a"); edgeEngine.edge("one", "a", "a");
        assertEquals("EDGES", assertThrows(AnalysisFailure.class, () -> edgeEngine.edge("two", "a", "a")).detail().constraint());
        var cancelled = run(); cancelled.cancellation().cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> new WccEngine(cancelled).compute("m"));
        var timed = new AnalysisRun(small, new QueryCancellation(), ignored -> {});
        Thread.sleep(110);
        assertThrows(Query.ExecutionTimeout.class, () -> new WccEngine(timed).compute("m"));
    }
}
