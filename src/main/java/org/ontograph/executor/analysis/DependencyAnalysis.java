package org.ontograph.executor.analysis;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;

import org.ontograph.model.GraphValue;

/** 冻结的有界有向投影：稳定拓扑排序及迭代DFS证据，不依赖递归深度。 */
public final class DependencyAnalysis {
    private static final int VISITING = 1;
    private static final int VISITED = 2;
    private DependencyAnalysis() {}

    public record Result(boolean hasCycle, GraphValue.Path cycle, List<String> topologicalOrder, String digest) {}

    public static Result analyze(Map<String, GraphValue.Vertex> vertices, Collection<GraphValue.Edge> edges,
                                 String mappingIdentity, AnalysisScope scope) throws SQLException {
        var adjacency = new TreeMap<String, List<GraphValue.Edge>>();
        var indegree = new HashMap<String, Integer>();
        for (String id : vertices.keySet()) {
            scope.check();
            adjacency.put(id, new ArrayList<>());
            indegree.put(id, 0);
        }
        var sorted = new ArrayList<>(edges);
        // 比较器也检查取消，避免排序成为无期限的CPU段。
        try {
            sorted.sort((a, b) -> {
                try { scope.check(); } catch (SQLException error) { throw new SortInterrupted(error); }
                return a.elementId().compareTo(b.elementId());
            });
        } catch (SortInterrupted error) { throw (SQLException) error.getCause(); }
        scope.check();
        for (var edge : sorted) {
            scope.check();
            if (!vertices.containsKey(edge.source()) || !vertices.containsKey(edge.target()))
                throw new SQLException("依赖投影含不在输入集合的端点");
            adjacency.get(edge.source()).add(edge);
            indegree.compute(edge.target(), (ignored, n) -> n + 1);
        }
        var ready = new PriorityQueue<String>();
        for (var item : indegree.entrySet()) if (item.getValue() == 0) ready.add(item.getKey());
        var order = new ArrayList<String>();
        while (!ready.isEmpty()) {
            scope.check();
            String vertex = ready.remove();
            order.add(vertex);
            for (var edge : adjacency.get(vertex)) {
                scope.check();
                if (indegree.compute(edge.target(), (ignored, n) -> n - 1) == 0) ready.add(edge.target());
            }
        }
        String digest = digest(vertices, sorted, mappingIdentity, scope);
        if (order.size() == vertices.size()) return new Result(false, null, List.copyOf(order), digest);
        return new Result(true, witness(vertices, adjacency, scope), null, digest);
    }

    private static final class SortInterrupted extends RuntimeException {
        SortInterrupted(SQLException cause) { super(cause); }
    }

    private record Frame(String vertex, Iterator<GraphValue.Edge> edges) {}

    private static GraphValue.Path witness(Map<String, GraphValue.Vertex> vertices,
                                          Map<String, List<GraphValue.Edge>> adjacency,
                                          AnalysisScope scope) throws SQLException {
        var color = new HashMap<String, Integer>();
        var parent = new HashMap<String, GraphValue.Edge>();
        var stack = new ArrayDeque<Frame>();
        for (String root : adjacency.keySet()) {
            scope.check();
            if (color.containsKey(root)) continue;
            color.put(root, VISITING);
            stack.push(new Frame(root, adjacency.get(root).iterator()));
            while (!stack.isEmpty()) {
                scope.check();
                var frame = stack.peek();
                if (!frame.edges().hasNext()) {
                    color.put(frame.vertex(), VISITED);
                    stack.pop();
                    continue;
                }
                var edge = frame.edges().next();
                int state = color.getOrDefault(edge.target(), 0);
                if (state == 0) {
                    parent.put(edge.target(), edge);
                    color.put(edge.target(), VISITING);
                    stack.push(new Frame(edge.target(), adjacency.get(edge.target()).iterator()));
                } else if (state == VISITING) {
                    var path = new ArrayList<GraphValue.Edge>();
                    String cursor = edge.source();
                    while (!cursor.equals(edge.target())) {
                        scope.check();
                        var previous = parent.get(cursor);
                        path.add(previous);
                        cursor = previous.source();
                    }
                    Collections.reverse(path);
                    path.add(edge);
                    var nodes = new ArrayList<GraphValue.Vertex>();
                    nodes.add(vertices.get(edge.target()));
                    for (var item : path) {
                        scope.check();
                        nodes.add(vertices.get(item.target()));
                    }
                    return new GraphValue.Path(nodes, path);
                }
            }
        }
        throw new SQLException("依赖投影拓扑与环证据不一致");
    }

    /** 长度前缀消除文本分隔符歧义；包含版本、映射、关系集合、孤立点和真实方向。 */
    private static String digest(Map<String, GraphValue.Vertex> vertices, List<GraphValue.Edge> edges,
                                 String mappingIdentity, AnalysisScope scope) throws SQLException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            field(hash, "ontograph-induced-v1");
            field(hash, mappingIdentity);
            for (String vertex : new TreeSet<>(vertices.keySet())) {
                scope.check();
                field(hash, "V");
                field(hash, vertex);
            }
            for (var edge : edges) {
                scope.check();
                field(hash, "E");
                field(hash, edge.elementId());
                field(hash, edge.source());
                field(hash, edge.target());
            }
            return "v1:" + HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static void field(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
