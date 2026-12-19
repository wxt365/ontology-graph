package org.ontograph.executor.frontier;

import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.WeightedProjectionSql;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QuerySummary;
import org.ontograph.observability.QueryObservation.WeightedStage;
import org.ontograph.planner.Compiler;
import org.ontograph.planner.WeightedShortestPathProcedure;
import org.ontograph.planner.WeightedShortestPathProcedure.Direction;
import org.ontograph.planner.WeightedShortestPathProcedure.Options;

/** 每个请求独立加载和校验完整带权投影，按规范元素身份稳定选路。 */
public final class WeightedShortestPath {
    private static final String CONSISTENCY = "MATERIALIZED_OBSERVATION";
    private final WeightedShortestPathLimits limits;
    private final Query.ExecutionLimits bytes;
    private final QueryCancellation cancellation;
    private final long deadline;
    private final SortedMap<String, GraphValue.Vertex> nodes = new TreeMap<>();
    private final SortedMap<String, WeightedEdge> edges = new TreeMap<>();
    private final Query.ResultBudget projection;
    private long recoveryNanos;

    private record WeightedEdge(GraphValue.Edge value, BigDecimal cost) {}
    private record Step(String next, WeightedEdge edge) {}
    private record Entry(String node, BigDecimal cost) {}
    private record Previous(String node, WeightedEdge edge) {}
    record PathResult(GraphValue.Path path, BigDecimal cost) {}

    WeightedShortestPath(QueryCancellation cancellation, Query.ExecutionLimits bytes,
                         WeightedShortestPathLimits limits, long deadline) {
        this.cancellation = cancellation;
        this.bytes = bytes;
        this.limits = limits;
        this.deadline = deadline;
        this.projection = new Query.ResultBudget(bytes);
    }

    public static List<List<Object>> execute(String graph, Schema schema, Options options, Connection db,
            QueryCancellation cancellation, Query.ExecutionLimits bytes, WeightedShortestPathLimits limits,
            long deadline) throws SQLException {
        var run = new WeightedShortestPath(cancellation, bytes, limits, deadline);
        run.check();
        long started = System.nanoTime();
        var columns = new HashMap<String, Map<String, String>>();
        MappingStore.validateColumns(schema, db, columns, deadline, cancellation);
        String type = WeightedShortestPathProcedure.weightType(schema, options, columns);
        var relation = schema.edges().get(options.relationshipType());
        for (String label : new LinkedHashSet<>(List.of(relation.from(), relation.to()))) {
            var plan = WeightedProjectionSql.vertices(schema, label, limits.maxVertices());
            // DISTINCT 已消除完全相同的行，同一标签内再次出现同键必为属性冲突。
            var seen = new HashSet<String>();
            for (var row : run.read(db, plan)) {
                var vertex = (GraphValue.Vertex) row.getFirst();
                if (!seen.add(vertex.elementId())) throw new SQLException("同一标签的顶点身份存在属性冲突");
                run.addVertex(vertex);
            }
        }
        String start = run.endpoint(graph, schema, options.source(), columns, db);
        String finish = run.endpoint(graph, schema, options.target(), columns, db);
        var plan = WeightedProjectionSql.edges(schema, options.relationshipType(), limits.maxEdges());
        var edgeRows = run.read(db, plan);
        long loaded = System.nanoTime();
        for (var row : edgeRows) {
            var edge = (GraphValue.Edge) row.getFirst();
            if (!run.nodes.containsKey(edge.source()) || !run.nodes.containsKey(edge.target()))
                throw new SQLException("带权投影读取期间端点集合发生变化");
            Object value = edge.properties().get(options.weightProperty());
            run.addEdge(edge, weight(value, type));
        }
        String digest = run.digest(options);
        long validated = System.nanoTime();
        var path = run.search(start, finish, options.direction());
        run.check();
        // 四段计时互不重叠，仅在完成完整搜索时成组记录。
        var observation = cancellation.observation();
        long searched = System.nanoTime();
        observation.weightedDuration(WeightedStage.LOAD, loaded - started);
        observation.weightedDuration(WeightedStage.VALIDATE, validated - loaded);
        observation.weightedDuration(WeightedStage.SEARCH, searched - validated - run.recoveryNanos);
        observation.weightedDuration(WeightedStage.RECOVER, run.recoveryNanos);
        if (path == null) return List.of(Arrays.asList(null, null, false, digest, CONSISTENCY));
        return List.of(List.of(path.path(), format(path.cost()), true, digest, CONSISTENCY));
    }

    private List<List<Object>> read(Connection db, Compiler.Plan plan) throws SQLException {
        check();
        long remaining = deadline - System.nanoTime();
        int seconds = (int) Math.max(1, (remaining + 999_999_999L) / 1_000_000_000L);
        var rows = Query.execute(db, plan, Math.min(bytes.timeoutSeconds(), seconds), cancellation, bytes);
        check();
        return rows;
    }

    private String endpoint(String graph, Schema schema, WeightedShortestPathProcedure.Endpoint endpoint,
                            Map<String, Map<String, String>> columns, Connection db) throws SQLException {
        var selected = ElementLookup.decode(graph, schema, endpoint.elementId(), endpoint.label());
        Object key = selected.key(schema, columns);
        String id = GraphValue.elementId(false, selected.identity(), key);
        var vertex = nodes.get(id);
        if (vertex == null) throw new ElementLookup.NotFound();
        if (!vertex.labels().contains(selected.label())
                && read(db, WeightedProjectionSql.contains(schema.vertices().get(selected.label()), key)).isEmpty())
            throw new ElementLookup.NotFound();
        return id;
    }

    void addVertex(GraphValue.Vertex vertex) throws SQLException {
        check();
        var old = nodes.get(vertex.elementId());
        if (old == null) {
            limit("VERTICES", limits.maxVertices(), nodes.size() + 1);
            projection.addRow(List.of(vertex));
            nodes.put(vertex.elementId(), vertex);
            return;
        }
        var properties = new LinkedHashMap<>(old.properties());
        for (var item : vertex.properties().entrySet()) {
            var previous = properties.putIfAbsent(item.getKey(), item.getValue());
            if (previous != null && !previous.equals(item.getValue()))
                throw new SQLException("同一顶点身份的源数据属性冲突");
        }
        if (old.labels().equals(vertex.labels()) && !old.properties().equals(vertex.properties()))
            throw new SQLException("同一顶点身份的源数据属性冲突");
        var labels = new LinkedHashSet<>(old.labels());
        labels.addAll(vertex.labels());
        projection.addRow(List.of(vertex));
        nodes.put(vertex.elementId(), new GraphValue.Vertex(vertex.elementId(), vertex.id(), List.copyOf(labels), properties));
    }

    void addEdge(GraphValue.Edge edge, BigDecimal cost) throws SQLException {
        check();
        if (cost.signum() < 0) throw new SQLException("权重不能为负数");
        limit("COST_DIGITS", limits.maxCostDigits(), cost.precision());
        var record = new WeightedEdge(edge, cost);
        var old = edges.putIfAbsent(edge.elementId(), record);
        if (old != null) {
            if (!old.equals(record)) throw new SQLException("同一边身份的源数据内容冲突");
            return;
        }
        limit("EDGES", limits.maxEdges(), edges.size());
        projection.addRow(List.of(edge));
    }

    /** 边按规范身份有序进入邻接表，等成本时保留首个前驱，零权环不改写已知路径。 */
    PathResult search(String source, String target, Direction direction) throws SQLException {
        check();
        var adjacency = new HashMap<String, List<Step>>();
        var indexBudget = new Query.ResultBudget(bytes);
        for (var edge : edges.values()) {
            check();
            var value = edge.value();
            indexBudget.addRow(List.of(value.source(), value.target(), value.elementId(), edge.cost()));
            if (direction != Direction.IN)
                adjacency.computeIfAbsent(value.source(), key -> new ArrayList<>()).add(new Step(value.target(), edge));
            if (direction != Direction.OUT)
                adjacency.computeIfAbsent(value.target(), key -> new ArrayList<>()).add(new Step(value.source(), edge));
        }
        var distance = new HashMap<String, BigDecimal>();
        var previous = new HashMap<String, Previous>();
        var queue = new PriorityQueue<>(Comparator.comparing(Entry::cost).thenComparing(Entry::node));
        var queueBudget = new Query.ResultBudget(bytes);
        distance.put(source, BigDecimal.ZERO);
        queue.add(new Entry(source, BigDecimal.ZERO));
        queueBudget.addRow(List.of(source, BigDecimal.ZERO));
        while (!queue.isEmpty()) {
            check();
            var current = queue.poll();
            if (distance.get(current.node()).compareTo(current.cost()) != 0) continue;
            if (current.node().equals(target)) {
                long started = System.nanoTime();
                var result = recover(source, current, previous);
                recoveryNanos = System.nanoTime() - started;
                return result;
            }
            for (var step : adjacency.getOrDefault(current.node(), List.of())) {
                check();
                BigDecimal candidate = current.cost().add(step.edge().cost());
                limit("COST_DIGITS", limits.maxCostDigits(), candidate.precision());
                var old = distance.get(step.next());
                if (old != null && candidate.compareTo(old) >= 0) continue;
                distance.put(step.next(), candidate);
                previous.put(step.next(), new Previous(current.node(), step.edge()));
                limit("QUEUE_ENTRIES", limits.maxQueueEntries(), queue.size() + 1);
                queueBudget.addRow(List.of(step.next(), candidate));
                queue.add(new Entry(step.next(), candidate));
            }
        }
        return null;
    }

    private PathResult recover(String source, Entry target, Map<String, Previous> previous) throws SQLException {
        var vertices = new ArrayList<GraphValue.Vertex>();
        var path = new ArrayList<GraphValue.Edge>();
        String current = target.node();
        BigDecimal total = BigDecimal.ZERO;
        vertices.add(nodes.get(current));
        while (!current.equals(source)) {
            check();
            var prior = previous.get(current);
            if (prior == null || vertices.size() >= nodes.size()) throw new SQLException("加权路径前驱链不完整");
            path.add(prior.edge().value());
            total = total.add(prior.edge().cost());
            current = prior.node();
            vertices.add(nodes.get(current));
        }
        if (total.compareTo(target.cost()) != 0) throw new SQLException("加权路径回溯成本不一致");
        Collections.reverse(vertices);
        Collections.reverse(path);
        return new PathResult(new GraphValue.Path(vertices, path), total);
    }

    private static BigDecimal weight(Object value, String type) throws SQLException {
        // Connector/J可能用字符串承载Doris的128位整数，仅在已确认列类型时接受。
        if (type.startsWith("largeint") && value instanceof String text && text.matches("-?[0-9]{1,39}"))
            return new BigDecimal(text);
        if (value instanceof BigDecimal number) return number;
        if (value instanceof BigInteger number) return new BigDecimal(number);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return BigDecimal.valueOf(((Number) value).longValue());
        throw new SQLException("权重必须是非空整数或DECIMAL");
    }

    private void check() throws SQLException {
        cancellation.check();
        if (deadline - System.nanoTime() <= 0)
            throw new Query.ExecutionTimeout("加权最短路径超时", limits.timeoutMs());
    }

    private static void limit(String name, int maximum, int observed) {
        if (observed > maximum) throw new Query.ResultLimit("带权投影或搜索超过预算 " + name,
                new QuerySummary.Limit("WEIGHTED_" + name, maximum, (long) observed));
    }

    private static String format(BigDecimal value) {
        return value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString();
    }

    /** 有序遍历并按UTF-8字节长度编码，业务键含换行或分隔符时仍保留字段边界。 */
    private String digest(Options options) throws SQLException {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            fields(md, "weighted-v2", Long.toString(options.mappingVersion()), options.relationshipType(),
                    options.direction().name(), options.weightProperty(), Integer.toString(nodes.size()));
            for (String id : nodes.keySet()) {
                check();
                fields(md, id);
            }
            for (var record : edges.values()) {
                check();
                var edge = record.value();
                fields(md, edge.elementId(), edge.source(), edge.target(), format(record.cost()));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new SQLException("无法计算输入摘要", error);
        }
    }

    private static void fields(MessageDigest md, String... values) {
        for (String value : values) {
            byte[] data = value.getBytes(StandardCharsets.UTF_8);
            md.update(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
            md.update(data);
        }
    }
}
