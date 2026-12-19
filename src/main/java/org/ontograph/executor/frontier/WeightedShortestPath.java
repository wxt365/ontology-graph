package org.ontograph.executor.frontier;

import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation;
import org.ontograph.planner.WeightedShortestPathProcedure;

/** 请求内完整物化后执行的精确非负权Dijkstra。 */
public final class WeightedShortestPath {
    private static final String CONSISTENCY = "MATERIALIZED_OBSERVATION";

    private record NodeKey(String label, String value) implements Comparable<NodeKey> {
        @Override public int compareTo(NodeKey other) {
            int labelOrder = label.compareTo(other.label);
            return labelOrder != 0 ? labelOrder : value.compareTo(other.value);
        }
    }

    private record Node(NodeKey key, GraphValue.Vertex value) {
    }

    private record EdgeRec(String id, NodeKey source, NodeKey target, BigDecimal weight, GraphValue.Edge value) {
    }

    private record Step(NodeKey next, EdgeRec edge, boolean reversed) {
    }

    private record QueueEntry(NodeKey node, BigDecimal cost) {
    }

    private record Previous(NodeKey node, EdgeRec edge, boolean reversed) {
    }

    private WeightedShortestPath() {
    }

    public static List<List<Object>> execute(String graph, Schema schema, WeightedShortestPathProcedure.Options options,
            Connection db, QueryCancellation cancellation, Query.ExecutionLimits executionLimits,
            WeightedShortestPathLimits limits, QueryObservation observation) throws SQLException {
        long started = System.nanoTime();
        long deadline = started + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
        var columns = new HashMap<String, Map<String, String>>();
        MappingStore.validateColumns(schema, db, columns, deadline, cancellation);
        var edge = schema.edges().get(options.relationshipType());
        if (edge == null) throw new IllegalArgumentException("relationshipType不存在：" + options.relationshipType());
        if (!edge.properties().containsKey(options.weightProperty()))
            throw new IllegalArgumentException("weightProperty不是该关系的映射属性：" + options.weightProperty());
        validateWeightType(columns.get(edge.table()), edge.properties().get(options.weightProperty()));

        var source = ElementLookup.decode(graph, schema, options.source().elementId(), options.source().label());
        var target = ElementLookup.decode(graph, schema, options.target().elementId(), options.target().label());
        Object sourceKey = source.key(schema, columns);
        Object targetKey = target.key(schema, columns);
        var nodes = new LinkedHashMap<NodeKey, Node>();
        loadVertices(schema, columns, db, cancellation, deadline, limits, executionLimits, edge.from(), nodes);
        loadVertices(schema, columns, db, cancellation, deadline, limits, executionLimits, edge.to(), nodes);
        var edges = loadEdges(schema, columns, db, cancellation, deadline, limits, executionLimits, options.relationshipType(), edge,
                options.weightProperty(), nodes);
        var sourceKeyId = new NodeKey(schema.identityLabel(source.label()), GraphValue.sourceId(sourceKey));
        var targetKeyId = new NodeKey(schema.identityLabel(target.label()), GraphValue.sourceId(targetKey));
        if (!nodes.containsKey(sourceKeyId) || !nodes.containsKey(targetKeyId)) throw new ElementLookup.NotFound();
        String digest = digest(options, nodes, edges);
        var path = dijkstra(sourceKeyId, targetKeyId, nodes, edges, options.direction(), cancellation, deadline, limits);
        if (path == null) return List.of(Arrays.asList(null, null, false, digest, CONSISTENCY));
        return List.of(List.of(path.path, format(path.cost), true, digest, CONSISTENCY));
    }

    private record PathResult(GraphValue.Path path, BigDecimal cost) {
    }

    private static PathResult dijkstra(NodeKey source, NodeKey target, Map<NodeKey, Node> nodes,
                                       List<EdgeRec> edges, WeightedShortestPathProcedure.Direction direction,
                                       QueryCancellation cancellation, long deadline,
                                       WeightedShortestPathLimits limits) throws SQLException {
        var adjacency = new HashMap<NodeKey, List<Step>>();
        for (var edge : edges) {
            adjacency.computeIfAbsent(edge.source(), ignored -> new ArrayList<>()).add(new Step(edge.target(), edge, false));
            if (direction != WeightedShortestPathProcedure.Direction.OUT)
                adjacency.computeIfAbsent(edge.target(), ignored -> new ArrayList<>()).add(new Step(edge.source(), edge, true));
            if (direction == WeightedShortestPathProcedure.Direction.IN)
                adjacency.computeIfAbsent(edge.source(), ignored -> new ArrayList<>()).removeIf(step -> step.edge() == edge && !step.reversed());
        }
        for (var values : adjacency.values()) values.sort(Comparator.comparing((Step step) -> step.edge().id())
                .thenComparing(Step::next));
        var distance = new HashMap<NodeKey, BigDecimal>();
        var previous = new HashMap<NodeKey, Previous>();
        var queue = new PriorityQueue<>(Comparator.comparing(QueueEntry::cost).thenComparing(QueueEntry::node));
        distance.put(source, BigDecimal.ZERO);
        queue.add(new QueueEntry(source, BigDecimal.ZERO));
        while (!queue.isEmpty()) {
            check(cancellation, deadline);
            if (queue.size() > limits.maxQueueEntries()) throw new Query.ResultLimit("加权最短路径队列超过预算");
            var current = queue.poll();
            var known = distance.get(current.node());
            if (known == null || known.compareTo(current.cost()) != 0) continue;
            if (current.node().equals(target)) break;
            for (var step : adjacency.getOrDefault(current.node(), List.of())) {
                check(cancellation, deadline);
                BigDecimal candidate = current.cost().add(step.edge().weight());
                validateCost(candidate, limits.maxCostDigits());
                var old = distance.get(step.next());
                if (old != null && candidate.compareTo(old) >= 0) continue;
                distance.put(step.next(), candidate);
                previous.put(step.next(), new Previous(current.node(), step.edge(), step.reversed()));
                queue.add(new QueueEntry(step.next(), candidate));
                if (queue.size() > limits.maxQueueEntries()) throw new Query.ResultLimit("加权最短路径队列超过预算");
            }
        }
        if (!distance.containsKey(target)) return null;
        var vertices = new ArrayList<GraphValue.Vertex>();
        var edgeValues = new ArrayList<GraphValue.Edge>();
        var current = target;
        vertices.add(nodes.get(current).value());
        int guard = 0;
        while (!current.equals(source)) {
            if (++guard > nodes.size()) throw new SQLException("加权路径前驱链不完整");
            var prior = previous.get(current);
            if (prior == null) throw new SQLException("加权路径前驱缺失");
            edgeValues.add(prior.edge().value());
            current = prior.node();
            vertices.add(nodes.get(current).value());
        }
        Collections.reverse(vertices);
        Collections.reverse(edgeValues);
        return new PathResult(new GraphValue.Path(vertices, edgeValues), distance.get(target));
    }

    private static void loadVertices(Schema schema, Map<String, Map<String, String>> columns, Connection db,
                                     QueryCancellation cancellation, long deadline, WeightedShortestPathLimits limits,
                                     Query.ExecutionLimits executionLimits, String label, Map<NodeKey, Node> nodes) throws SQLException {
        var mapping = schema.vertices().get(label);
        var fields = new ArrayList<String>();
        mapping.ids().forEach(column -> fields.add(Schema.ident(column)));
        mapping.properties().forEach((ignored, column) -> fields.add(Schema.ident(column)));
        String sql = "SELECT " + String.join(",", fields) + " FROM " + Schema.ident(mapping.table())
                + " LIMIT " + (limits.maxVertices() + 1);
        try (var call = cancellation.statement(); var statement = db.prepareStatement(sql)) {
            statement.setQueryTimeout(seconds(deadline));
            try (var registered = cancellation.register(statement); var rows = statement.executeQuery()) {
                call.executing();
                int count = 0;
                while (rows.next()) {
                    check(cancellation, deadline); call.row();
                    if (++count > limits.maxVertices()) throw new Query.ResultLimit("加权最短路径顶点投影超过预算");
                    Object key = key(rows, 0, mapping.ids().size());
                    var nodeKey = new NodeKey(schema.identityLabel(label), GraphValue.sourceId(key));
                    var properties = new LinkedHashMap<String, Object>();
                    int offset = mapping.ids().size() + 1;
                    for (String property : mapping.properties().keySet()) {
                        Object value = rows.getObject(offset++); if (value != null) properties.put(property, value);
                    }
                    var vertex = new GraphValue.Vertex(GraphValue.elementId(false, schema.identityLabel(label), key),
                            GraphValue.sourceId(key), List.of(label), properties);
                    var old = nodes.get(nodeKey);
                    if (old != null && !old.value().properties().equals(vertex.properties()))
                        throw new SQLException("同一顶点身份的源数据属性冲突");
                    if (old == null) nodes.put(nodeKey, new Node(nodeKey, vertex));
                    else if (!old.value().labels().contains(label)) {
                        var labels = new ArrayList<>(old.value().labels()); labels.add(label);
                        nodes.put(nodeKey, new Node(nodeKey, new GraphValue.Vertex(old.value().elementId(), old.value().id(), labels,
                                old.value().properties())));
                    }
                }
                call.success();
            }
        }
    }

    private static List<EdgeRec> loadEdges(Schema schema, Map<String, Map<String, String>> columns, Connection db,
                                           QueryCancellation cancellation, long deadline, WeightedShortestPathLimits limits,
                                           Query.ExecutionLimits executionLimits, String edgeLabel, Schema.Mapping mapping, String weightProperty,
                                           Map<NodeKey, Node> nodes) throws SQLException {
        var fields = new ArrayList<String>();
        mapping.ids().forEach(column -> fields.add(Schema.ident(column)));
        mapping.sources().forEach(column -> fields.add(Schema.ident(column)));
        mapping.targets().forEach(column -> fields.add(Schema.ident(column)));
        fields.add(Schema.ident(mapping.properties().get(weightProperty)));
        mapping.properties().forEach((name, column) -> { if (!name.equals(weightProperty)) fields.add(Schema.ident(column)); });
        String sql = "SELECT " + String.join(",", fields) + " FROM " + Schema.ident(mapping.table())
                + " LIMIT " + (limits.maxEdges() + 1);
        var result = new LinkedHashMap<String, EdgeRec>();
        try (var call = cancellation.statement(); var statement = db.prepareStatement(sql)) {
            statement.setQueryTimeout(seconds(deadline));
            try (var registered = cancellation.register(statement); var rows = statement.executeQuery()) {
                call.executing(); int count = 0;
                while (rows.next()) {
                    check(cancellation, deadline); call.row();
                    if (++count > limits.maxEdges()) throw new Query.ResultLimit("加权最短路径边投影超过预算");
                    int offset = 0; Object id = key(rows, offset, mapping.ids().size()); offset += mapping.ids().size();
                    Object source = key(rows, offset, mapping.sources().size()); offset += mapping.sources().size();
                    Object target = key(rows, offset, mapping.targets().size()); offset += mapping.targets().size();
                    BigDecimal weight = weight(rows.getObject(offset++ + 1), limits.maxCostDigits());
                    var sourceKey = new NodeKey(schema.identityLabel(mapping.from()), GraphValue.sourceId(source));
                    var targetKey = new NodeKey(schema.identityLabel(mapping.to()), GraphValue.sourceId(target));
                    if (!nodes.containsKey(sourceKey) || !nodes.containsKey(targetKey)) continue;
                    var properties = new LinkedHashMap<String, Object>(); properties.put(weightProperty, weight);
                    for (String name : mapping.properties().keySet()) if (!name.equals(weightProperty)) {
                        Object value = rows.getObject(offset++ + 1); if (value != null) properties.put(name, value);
                    }
                    String edgeId = GraphValue.sourceId(id);
                    var edge = new GraphValue.Edge(GraphValue.elementId(true, edgeLabel, id), edgeId, edgeLabel,
                            nodes.get(sourceKey).value().elementId(), nodes.get(targetKey).value().elementId(), properties);
                    var record = new EdgeRec(edgeId, sourceKey, targetKey, weight, edge);
                    var old = result.putIfAbsent(edgeId, record);
                    if (old != null && (!old.source().equals(sourceKey) || !old.target().equals(targetKey)
                            || old.weight().compareTo(weight) != 0 || !old.value().properties().equals(edge.properties())))
                        throw new SQLException("同一边身份的源数据内容冲突");
                }
                call.success();
            }
        }
        return List.copyOf(result.values());
    }

    private static Object key(ResultSet rows, int offset, int width) throws SQLException {
        var values = new ArrayList<Object>(); for (int i = 0; i < width; i++) values.add(rows.getObject(offset + i + 1));
        if (values.stream().anyMatch(Objects::isNull)) throw new SQLException("加权路径输入键不能为NULL");
        return width == 1 ? values.getFirst() : new GraphKey.Tuple(values);
    }

    private static BigDecimal weight(Object value, int maxDigits) throws SQLException {
        if (value instanceof BigDecimal decimal) { validateCost(decimal, maxDigits); return decimal; }
        if (value instanceof BigInteger integer) { var result = new BigDecimal(integer); validateCost(result, maxDigits); return result; }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            var result = BigDecimal.valueOf(((Number) value).longValue()); validateCost(result, maxDigits); return result;
        }
        throw new SQLException("权重必须是整数或DECIMAL");
    }

    private static void validateWeightType(Map<String, String> columns, String column) {
        String type = columns.get(column).toLowerCase(Locale.ROOT).replace(" ", "");
        if (!type.matches("(tinyint|smallint|int|integer|bigint|largeint)(\\(\\d+\\))?|decimal(v2|v3)?\\(\\d+,\\d+\\)"))
            throw new IllegalArgumentException("权重列只允许整数或DECIMAL：" + column);
        if (type.startsWith("decimal")) {
            int open = type.indexOf('('), comma = type.indexOf(',');
            int precision = Integer.parseInt(type.substring(open + 1, comma));
            int scale = Integer.parseInt(type.substring(comma + 1, type.length() - 1));
            if (precision > 38 || scale > 18) throw new IllegalArgumentException("DECIMAL权重精度最多38、scale最多18");
        }
    }

    private static void validateCost(BigDecimal value, int maxDigits) throws SQLException {
        if (value.signum() < 0 || value.precision() > 38 || value.precision() > maxDigits)
            throw new SQLException("权重必须是非负且在精度预算内");
    }

    private static int seconds(long deadline) { return (int) Math.max(1, Math.min(60,
            (deadline - System.nanoTime() + 999_999_999L) / 1_000_000_000L)); }
    private static void check(QueryCancellation cancellation, long deadline) throws SQLException {
        cancellation.check(); if (deadline - System.nanoTime() <= 0) throw new Query.ExecutionTimeout("加权最短路径超时", 1);
    }

    private static String format(BigDecimal value) { return value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString(); }

    private static String digest(WeightedShortestPathProcedure.Options options, Map<NodeKey, Node> nodes, List<EdgeRec> edges) throws SQLException {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            var values = new ArrayList<String>(); values.add("v=" + options.mappingVersion()); values.add("r=" + options.relationshipType());
            values.add("d=" + options.direction()); values.add("w=" + options.weightProperty());
            nodes.values().stream().map(node -> "N|" + node.key().label() + "|" + node.key().value()).sorted().forEach(values::add);
            edges.stream().map(edge -> "E|" + edge.id() + "|" + edge.source() + "|" + edge.target() + "|" + format(edge.weight())).sorted().forEach(values::add);
            return HexFormat.of().formatHex(md.digest(String.join("\n", values).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new SQLException("无法计算输入摘要", error); }
    }
}
