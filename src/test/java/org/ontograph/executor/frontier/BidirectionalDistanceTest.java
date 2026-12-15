package org.ontograph.executor.frontier;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

/** 独立邻接模拟器核对双向距离，不按被测搜索的顺序预填SQL回复。 */
class BidirectionalDistanceTest {
    private record Edge(long from, long to, long id) { }

    private static List<List<Object>> execute(List<Edge> edges, long source, long target, int hops,
            ShortestPathLimits limits, AtomicInteger calls) throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        String text = "MATCH (a:person {name:'a'}),(b:person {name:'b'}),"
                + "p=shortestPath((a)-[:knows*.." + hops + "]-(b)) "
                + "RETURN CASE p IS NULL WHEN true THEN -1 ELSE length(p) END";
        var query = (ShortestPath) Compiler.compile(schema, text, Map.of(), 100,
                TraversalLimits.DEFAULT, limits).execution();
        GraphElements.Runner runner = plan -> {
            calls.incrementAndGet();
            if (plan.parameters().equals(List.of("a"))) return List.of(List.of(source));
            if (plan.parameters().equals(List.of("b"))) return List.of(List.of(target));
            boolean reverse = plan.sql().contains("WHERE e.`target_id` IN");
            var batch = new HashSet<>(plan.parameters());
            var grouped = new TreeMap<Long, List<Object>>();
            for (var edge : edges) {
                long from = reverse ? edge.to : edge.from;
                long to = reverse ? edge.from : edge.to;
                if (!batch.contains(from) || reverse && from == to) continue;
                var previous = grouped.get(to);
                if (previous == null || (long) previous.getFirst() > from)
                    grouped.put(to, List.of(from, to, edge.id));
            }
            int limit = Integer.parseInt(plan.sql().substring(plan.sql().lastIndexOf(" LIMIT ") + 7));
            return grouped.values().stream().limit(limit).toList();
        };
        return query.executeWithRunner(runner, new QueryCancellation());
    }

    @Test
    void execute_wideFrontier_usesSmallTargetSideWithinOriginalNeighborBudget() throws Exception {
        var edges = new ArrayList<Edge>();
        edges.add(new Edge(0, 1, edges.size()));
        for (long left = 2; left < 515; left++) {
            edges.add(new Edge(1, left, edges.size()));
            for (long right = 1000; right < 1513; right++)
                edges.add(new Edge(left, right, edges.size()));
        }
        edges.add(new Edge(2, 9000, edges.size()));
        edges.add(new Edge(9000, 10000, edges.size()));
        var limits = new ShortestPathLimits(10000, 600, 512, 5000);
        var calls = new AtomicInteger();
        assertEquals(List.of(List.of(4)), execute(edges, 0, 10000, 4, limits, calls));
        assertTrue(calls.get() <= 10, "大前沿应改为扩展目标端的小前沿");
        assertEquals(List.of(List.of(-1)), execute(edges, 0, 10000, 3, limits, new AtomicInteger()));
        assertEquals(List.of(List.of(-1)), execute(edges, 0, 20000, 8, limits, new AtomicInteger()));
    }

    @Test
    void execute_randomGraphs_matchIndependentBoundedBfs() throws Exception {
        var random = new Random(20261214);
        for (int sample = 0; sample < 80; sample++) {
            int size = 12;
            var edges = new ArrayList<Edge>();
            var adjacency = new ArrayList<Set<Integer>>();
            for (int i = 0; i < size; i++) adjacency.add(new HashSet<>());
            for (int i = 0; i < 28; i++) {
                int a = random.nextInt(size), b = random.nextInt(size);
                edges.add(new Edge(a, b, i));
                adjacency.get(a).add(b);
                adjacency.get(b).add(a);
            }
            int source = random.nextInt(size), target = random.nextInt(size), maximum = random.nextInt(7);
            var distance = new int[size];
            Arrays.fill(distance, -1);
            distance[source] = 0;
            var pending = new ArrayDeque<Integer>();
            pending.add(source);
            while (!pending.isEmpty()) {
                int vertex = pending.removeFirst();
                if (distance[vertex] == maximum) continue;
                for (int next : adjacency.get(vertex)) if (distance[next] == -1) {
                    distance[next] = distance[vertex] + 1;
                    pending.add(next);
                }
            }
            assertEquals(List.of(List.of(distance[target])), execute(edges, source, target, maximum,
                    new ShortestPathLimits(100, 100, 1, 5000), new AtomicInteger()), "图样本 " + sample);
        }
    }
}
