package org.ontograph.analysis;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;

/** 有界完整投影上的弱连通分量。点身份排序稳定，分量代表不依赖加载顺序。 */
public final class WccEngine {
    public record Row(String elementId, String componentId, long componentSize) {
        public List<Object> values() { return List.of(elementId, componentId, componentSize); }
    }
    public record Result(List<Row> rows, long components, String inputDigest) {
        public Result { rows = List.copyOf(rows); }
    }
    private record Edge(int from, int to) {}
    private final SortedMap<String, Integer> vertices = new TreeMap<>();
    private final SortedMap<String, Edge> edges = new TreeMap<>();
    private final AnalysisRun run;

    public WccEngine(AnalysisRun run) { this.run = run; }
    public int vertices() { return vertices.size(); }
    public int edges() { return edges.size(); }

    public void vertex(String id) throws SQLException {
        run.check();
        if (vertices.containsKey(id)) return;
        run.vertex();
        // 字符串、树索引、并查集、结果行及排序引用的保守估算，不声称精确JVM内存峰值。
        run.allocate(384L + 8L * id.length());
        vertices.put(id, vertices.size());
    }

    public void edge(String id, String from, String to) throws SQLException {
        run.check();
        var a = vertices.get(from); var b = vertices.get(to);
        if (a == null || b == null) throw new AnalysisFailure(409, "ANALYSIS_INPUT_CHANGED",
                "读取边时出现冻结顶点集合外的端点，请在稳定源版本上重新提交新作业");
        var value = new Edge(a, b);
        var previous = edges.get(id);
        if (previous != null) {
            if (!previous.equals(value)) throw new AnalysisFailure(422, "ANALYSIS_EDGE_CONFLICT", "同一边身份对应不同端点");
            return;
        }
        run.edge(); run.allocate(192L + 4L * id.length());
        edges.put(id, value);
    }

    public Result compute(String mappingDigest) throws SQLException {
        run.check();
        int[] parent = new int[vertices.size()], sizes = new int[vertices.size()];
        var byIndex = new String[vertices.size()];
        for (var entry : vertices.entrySet()) {
            run.check(); int i = entry.getValue(); parent[i] = i; sizes[i] = 1; byIndex[i] = entry.getKey();
        }
        var digest = digest();
        field(digest, "ontograph-wcc-projection-v1"); field(digest, mappingDigest);
        for (var entry : vertices.entrySet()) { run.check(); field(digest, "V"); field(digest, entry.getKey()); }
        for (var entry : edges.entrySet()) {
            run.check();
            var edge = entry.getValue();
            field(digest, "E"); field(digest, entry.getKey());
            field(digest, byIndex[edge.from()]); field(digest, byIndex[edge.to()]);
            int a = root(parent, edge.from()), b = root(parent, edge.to());
            if (a != b) {
                if (sizes[a] < sizes[b]) { int tmp = a; a = b; b = tmp; }
                parent[b] = a; sizes[a] += sizes[b];
            }
        }
        var representatives = new HashMap<Integer, String>();
        for (var entry : vertices.entrySet()) {
            run.check(); representatives.putIfAbsent(root(parent, entry.getValue()), entry.getKey());
        }
        var rows = new ArrayList<Row>();
        for (var entry : vertices.entrySet()) {
            run.check(); int root = root(parent, entry.getValue());
            rows.add(new Row(entry.getKey(), representatives.get(root), sizes[root]));
        }
        run.check();
        return new Result(rows, representatives.size(), "v1:" + HexFormat.of().formatHex(digest.digest()));
    }

    private int root(int[] parents, int vertex) throws SQLException {
        while (parents[vertex] != vertex) {
            run.check(); parents[vertex] = parents[parents[vertex]]; vertex = parents[vertex];
        }
        return vertex;
    }

    /** 共用长度前缀字节编码，避免分隔符或复合身份造成摘要歧义。 */
    public static String hash(byte[] value) { return HexFormat.of().formatHex(digest().digest(value)); }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    private static void field(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
    }
}
