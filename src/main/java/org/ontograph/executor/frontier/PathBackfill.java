package org.ontograph.executor.frontier;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.frontier.VariablePath.*;
import org.ontograph.executor.sql.Query;
import org.ontograph.model.GraphValue;
import org.ontograph.executor.sql.GraphElements;

/** 仅回填最终结果引用的路径或边列表，沿用原请求的期限、连接和取消信号。 */
record PathBackfill(VariablePath plan, VariablePath.Request request) {
    List<List<Object>> materialize(List<List<Object>> rows, List<Trail> paths, List<Trail> trails) throws SQLException {
        if (plan.valueColumns().isEmpty()) return rows;
        var vertexIds = new LinkedHashMap<Key, Element>();
        var edgeIds = new LinkedHashMap<Key, Element>();
        for (var row : rows)
            for (var column : plan.valueColumns().entrySet()) {
                var trail = indexed(row.get(column.getKey()), column.getValue() == ValueKind.PATH ? paths : trails);
                boolean path = column.getValue() == ValueKind.PATH;
                for (var state = trail.tail(); ; state = state.parent()) {
                    if (path) vertexIds.putIfAbsent(state.vertex().key(), state.vertex());
                    if (state == trail.stop()) break;
                    edgeIds.putIfAbsent(state.edge().key(), state.edge());
                }
            }
        var cacheBudget = new Query.ResultBudget(request.executionLimits);
        var vertices = elements(false, vertexIds.values(), cacheBudget);
        var edges = elements(true, edgeIds.values(), cacheBudget);
        var assembled = new ArrayList<List<Object>>();
        var resultBudget = new Query.ResultBudget(request.executionLimits);
        for (var row : rows) {
            request.check();
            var values = new ArrayList<>(row);
            for (var column : plan.valueColumns().entrySet()) {
                boolean path = column.getValue() == ValueKind.PATH;
                var trail = indexed(row.get(column.getKey()), path ? paths : trails);
                var pathEdges = new ArrayList<GraphValue.Edge>();
                var pathVertices = new ArrayList<GraphValue.Vertex>();
                for (var state = trail.tail(); ; state = state.parent()) {
                    if (path) pathVertices.add((GraphValue.Vertex) required(vertices, state.vertex()));
                    if (state == trail.stop()) break;
                    var edge = (GraphValue.Edge) required(edges, state.edge());
                    String a = identity(state.parent().vertex()), b = identity(state.vertex());
                    boolean forward = edge.source().equals(a) && edge.target().equals(b);
                    boolean backward = edge.source().equals(b) && edge.target().equals(a);
                    if (!(state.direction().equals("OUT") ? forward : state.direction().equals("IN") ? backward : forward || backward))
                        throw new SQLException("遍历期间边端点发生变化，请重试查询");
                    pathEdges.add(edge);
                }
                Collections.reverse(pathEdges);
                Collections.reverse(pathVertices);
                values.set(column.getKey(), path ? new GraphValue.Path(pathVertices, pathEdges) : List.copyOf(pathEdges));
            }
            resultBudget.addRow(values);
            assembled.add(values);
        }
        return assembled;
    }

    private Map<Key, GraphValue> elements(boolean edge, Collection<Element> ids, Query.ResultBudget budget) throws SQLException {
        var requested = ids.stream().map(id -> new GraphElements.Id(id.label(), id.id())).toList();
        var loaded = GraphElements.read(plan.schema(), edge, requested, plan.limits().batchSize(), null, budget, query -> {
            try (var timing = request.cancellation.observation().backfill()) {
                return request.run(query);
            }
        });
        var result = new HashMap<Key, GraphValue>();
        loaded.forEach((key, value) -> result.put(new Key(key.label(), key.id()), value));
        return result;
    }

    private String identity(Element element) {
        return GraphValue.elementId(false, plan.schema().identityLabel(element.label()), element.id());
    }

    private static GraphValue required(Map<Key, GraphValue> cache, Element element) throws SQLException {
        GraphValue value = cache.get(element.key());
        if (value == null) throw new SQLException("遍历期间图元素已不存在，请重试查询");
        return value;
    }

    private static <T> T indexed(Object value, List<T> states) throws SQLException {
        if (!(value instanceof Number number) || number.longValue() < 0 || number.longValue() >= states.size())
            throw new SQLException("Doris 返回了非法路径索引");
        return states.get(number.intValue());
    }
}
