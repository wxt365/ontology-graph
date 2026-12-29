package org.ontograph.executor.frontier;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

/** 独立邻接模拟器核对双向距离，不按被测搜索的顺序预填SQL回复。 */
class BidirectionalDistanceTest {
    /** 模拟器只解析SQL的读取方向与行上限，图距离预期仍由独立BFS计算。 */
    private static final Pattern ROW_LIMIT = Pattern.compile(" LIMIT ([0-9]+)");
    private record Edge(long from, long to, long id) { }

    private static List<List<Object>> neighbors(String sql, List<Object> parameters,
            List<Edge> edges, boolean sameLabel) {
        var limit = ROW_LIMIT.matcher(sql);
        int maximum = Integer.MAX_VALUE;
        while (limit.find()) maximum = Integer.parseInt(limit.group(1));
        if (sql.contains(" UNION ALL ")) {
            var branches = sql.split(" UNION ALL ", -1);
            assertEquals(2, branches.length);
            int half = parameters.size() / 2;
            var rows = new ArrayList<>(neighbors(branches[0], parameters.subList(0, half), edges, sameLabel));
            rows.addAll(neighbors(branches[1], parameters.subList(half, parameters.size()), edges, sameLabel));
            return rows.stream().limit(maximum).toList();
        }
        boolean reverse = sql.contains("WHERE e.`target_id` IN");
        var batch = new HashSet<>(parameters);
        var grouped = new TreeMap<Long, List<Object>>();
        for (var edge : edges) {
            long from = reverse ? edge.to : edge.from;
            long to = reverse ? edge.from : edge.to;
            if (!batch.contains(from) || sameLabel && reverse && from == to) continue;
            var previous = grouped.get(to);
            if (previous == null || (long) previous.getFirst() > from)
                grouped.put(to, List.of(from, to, edge.id));
        }
        var rows = grouped.values().stream().limit(maximum);
        return sql.contains(" AS edge_id") ? rows.toList()
                : rows.map(row -> List.of(row.get(0), row.get(1))).toList();
    }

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
            return neighbors(plan.sql(), plan.parameters(), edges, true);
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
        assertTrue(calls.get() <= 8, "目标端的小前沿应合并同映射的双向读取");
        assertEquals(List.of(List.of(-1)), execute(edges, 0, 10000, 3, limits, new AtomicInteger()));
        assertEquals(List.of(List.of(-1)), execute(edges, 0, 20000, 8, limits, new AtomicInteger()));
    }

    @Test
    void execute_smallFrontierWithHighFanout_searchesTargetBeforeExpensiveLayer() throws Exception {
        var edges = new ArrayList<Edge>();
        for (long left = 1; left <= 32; left++) {
            edges.add(new Edge(0, left, edges.size()));
            for (long right = 100; right < 300; right++)
                edges.add(new Edge(left, right, edges.size()));
        }
        edges.add(new Edge(1, 9000, edges.size()));
        edges.add(new Edge(9000, 10000, edges.size()));
        var calls = new AtomicInteger();
        // 第一层不足512个点，但继续从源端扩展将超出邻接预算；目标端只需两个小层。
        assertEquals(List.of(List.of(3)), execute(edges, 0, 10000, 3,
                new ShortestPathLimits(10000, 100, 512, 5000), calls));
        assertTrue(calls.get() <= 6, "距离搜索应提前切换方向，并合并相同映射的双向读取");
    }

    @Test
    void execute_crossLabelDistance_keepsSameNativeIdsDistinctWhenSearchingBackward() throws Exception {
        var schema = Schema.load(Path.of("examples/modern/schema.json"));
        var text = "MATCH (a:person {name:'a'}),(b:software {name:'b'}),"
                + "p=shortestPath((a)-[:knows|created*..3]-(b)) RETURN length(p)";
        var query = (ShortestPath) Compiler.compile(schema, text, Map.of(), 100).execution();
        var edges = Map.of("knows", List.of(new Edge(1, 2, 1), new Edge(2, 3, 2)),
                "created", List.of(new Edge(3, 1, 3), new Edge(1, 4, 4)));
        var targetExpanded = new AtomicBoolean();
        GraphElements.Runner runner = plan -> {
            // 人员1与软件1是不同顶点，不能把原生ID相同误判成零跳。
            if (plan.parameters().equals(List.of("a")) || plan.parameters().equals(List.of("b")))
                return List.of(List.of(1L));
            String relation = plan.sql().contains("FROM `internal`.`graph_demo`.`created` e") ? "created" : "knows";
            boolean reverse = plan.sql().contains("WHERE e.`target_id` IN");
            if (relation.equals("created") && reverse && plan.parameters().equals(List.of(1L)))
                targetExpanded.set(true);
            return neighbors(plan.sql(), plan.parameters(), edges.get(relation), relation.equals("knows"));
        };
        assertEquals(List.of(List.of(3)), query.executeWithRunner(runner, new QueryCancellation()));
        assertTrue(targetExpanded.get(), "应从软件目标反向沿created关系读取人员端");
    }

    @Test
    void execute_combinedDirections_stillCountsRepeatedNeighborsAndRejectsOverBudget() {
        var edges = List.of(new Edge(0, 1, 1), new Edge(0, 2, 2),
                new Edge(1, 3, 3), new Edge(3, 1, 4), new Edge(2, 3, 5));
        // 源端首层2条；目标端入/出方向合计3条，虽已存在长度2候选，也不能绕过邻接上限2。
        assertThrows(Query.TraversalLimit.class, () -> execute(edges, 0, 3, 2,
                new ShortestPathLimits(100, 2, 512, 5000), new AtomicInteger()));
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
            for (int batchSize : List.of(1, 512))
                assertEquals(List.of(List.of(distance[target])), execute(edges, source, target, maximum,
                        new ShortestPathLimits(100, 100, batchSize, 5000), new AtomicInteger()),
                        "图样本 " + sample + "，批量 " + batchSize);
        }
    }
}
