package org.ontograph.executor.frontier;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.DistanceScan;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.TraversalSql;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation;
import org.ontograph.observability.QuerySummary;
import org.ontograph.planner.Compiler;

/**
 * 有界的按类型 BFS，只保留一个最短前驱；与枚举所有路径的 Frontier 分开执行。
 */
public record ShortestPath(Schema schema, String startLabel, String finishLabel, List<VariablePath.Relation> relations,
                           Compiler.Plan start, Compiler.Plan finish, Direction direction, int maxHops,
                           List<Projection> projections,
                           ShortestPathLimits limits) implements Compiler.TraversalExecution {
    public enum Direction {OUT, IN, BOTH}

    public enum Value {PATH, LENGTH, NODES, RELATIONSHIPS, START, FINISH, START_PROPERTY, FINISH_PROPERTY, LEGACY_LENGTH}

    public record Projection(Value value, String property) {
    }

    private record VertexKey(String label, String id) {
    }

    private record State(GraphElements.Id vertex, State parent, GraphElements.Id edge, boolean reverse, int depth) {
    }

    public ShortestPath {
        relations = List.copyOf(relations);
        projections = List.copyOf(projections);
    }

    public boolean returnUnreachable() {
        return projections.stream().anyMatch(projection -> projection.value == Value.LEGACY_LENGTH);
    }

    List<List<Object>> execute(Connection db) throws SQLException {
        return execute(db, new QueryCancellation());
    }

    public List<List<Object>> execute(Connection db, QueryCancellation cancellation,
            Query.ExecutionLimits executionLimits) throws SQLException {
        cancellation.check();
        return new Request(db, cancellation, null, executionLimits).execute();
    }

    /**
     * 身份探索复用同一BFS及回填，外层runner补充元数据后的剩余预算和端点存在性检查。
     */
    public List<List<Object>> executeWithRunner(GraphElements.Runner runner, QueryCancellation cancellation) throws SQLException {
        return executeWithRunner(runner, cancellation, Query.ExecutionLimits.DEFAULT);
    }

    public List<List<Object>> executeWithRunner(GraphElements.Runner runner, QueryCancellation cancellation,
            Query.ExecutionLimits executionLimits) throws SQLException {
        cancellation.check();
        return new Request(null, cancellation, Objects.requireNonNull(runner), executionLimits).execute();
    }

    private VertexKey key(GraphElements.Id id) {
        return new VertexKey(schema.identityLabel(id.label()), GraphValue.sourceId(id.value()));
    }

    private String identity(GraphElements.Id id) {
        return GraphValue.elementId(false, schema.identityLabel(id.label()), id.value());
    }

    private final class Request {
        private final Connection db;
        private final QueryCancellation cancellation;
        private final GraphElements.Runner runner;
        private final Query.ExecutionLimits executionLimits;
        private final long deadline;
        private final boolean trace = projections.stream().anyMatch(projection -> switch (projection.value) {
            case PATH, NODES, RELATIONSHIPS -> true;
            default -> false;
        });

        Request(Connection db, QueryCancellation cancellation, GraphElements.Runner runner,
                Query.ExecutionLimits executionLimits) {
            this.db = db;
            this.cancellation = cancellation;
            this.runner = runner;
            this.executionLimits = Objects.requireNonNull(executionLimits);
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
        }

        List<List<Object>> execute() throws SQLException {
            var source = resolve(startLabel, start);
            var target = resolve(finishLabel, finish);
            if (source == null || target == null) return List.of();
            var tail = search(source, target);
            if (tail != null) cancellation.observation().add(QueryObservation.Work.CANDIDATES, 1);
            if (tail == null && !returnUnreachable()) return List.of();
            return project(tail, source, target);
        }

        private GraphElements.Id resolve(String label, Compiler.Plan query) throws SQLException {
            var rows = run(query);
            if (rows.size() > 1) throw new IllegalArgumentException("最短路径端点属性匹配多于一个顶点");
            if (rows.isEmpty()) return null;
            Object value = rows.getFirst().getFirst();
            if (!(value instanceof Number || value instanceof String || value instanceof GraphKey.Tuple))
                throw new IllegalArgumentException("最短路径端点必须返回完整原生身份键");
            return new GraphElements.Id(label, value);
        }

        private State search(GraphElements.Id source, GraphElements.Id target) throws SQLException {
            cancellation.observation().add(QueryObservation.Work.SEEDS, 1);
            cancellation.observation().add(QueryObservation.Work.STATES, 1);
            cancellation.observation().frontier(1);
            var root = new State(source, null, null, false, 0);
            var targetKey = key(target);
            if (key(source).equals(targetKey)) return root;
            var visited = new HashMap<VertexKey, Integer>();
            visited.put(key(source), 0);
            var visitedBudget = new Query.ResultBudget(executionLimits);
            visitedBudget.addRow(List.of(source.label(), source.value()));
            var frontier = new ArrayList<State>();
            frontier.add(root);
            var segment = new VariablePath.Segment(startLabel, finishLabel, relations, direction.name(), 0, maxHops, true);
            for (int depth = 0; depth < maxHops && !frontier.isEmpty(); depth++) {
                check();
                // 距离查询不需要保存前驱链。源端出现分支后，优先扩展两端中较小的前沿。
                // 批量大小只控制SQL绑定数量，不能据此预测下一层分支；单链与路径对象仍沿用原搜索。
                if (!trace && direction == Direction.BOTH && frontier.size() > 1)
                    return searchDistance(frontier, visited, target, visitedBudget, segment);
                cancellation.observation().add(QueryObservation.Work.LAYERS, 1);
                cancellation.observation().frontier(frontier.size());
                var groups = new LinkedHashMap<String, List<State>>();
                frontier.forEach(state -> groups.computeIfAbsent(schema.identityLabel(state.vertex.label()), kind -> new ArrayList<>()).add(state));
                var next = new ArrayList<State>();
                var layerBudget = new Query.ResultBudget(executionLimits);
                int neighbors = 0;
                try (var layer = cancellation.observation().layer(0, depth + 1, frontier.size(), true)) {
                    for (var group : groups.entrySet())
                        for (var expansion : TraversalSql.expansions(schema, segment, group.getKey())) {
                            var states = group.getValue();
                            for (int offset = 0; offset < states.size(); offset += limits.batchSize()) {
                                check();
                                var batch = states.subList(offset, Math.min(offset + limits.batchSize(), states.size()));
                                var parents = new HashMap<VertexKey, State>();
                                batch.forEach(state -> parents.put(key(state.vertex), state));
                                var ids = batch.stream().map(state -> state.vertex.value()).toList();
                                var rows = run(TraversalSql.neighbors(schema, expansion, ids, limits.maxNeighbors() - neighbors, true));
                                cancellation.observation().add(QueryObservation.Work.NEIGHBORS, rows.size());
                                neighbors += rows.size();
                                if (neighbors > limits.maxNeighbors())
                                    throw limit("单层邻接记录", limits.maxNeighbors());
                                for (var row : rows) {
                                    check();
                                    layerBudget.addRow(row);
                                    if (row.size() != 3 || row.stream().anyMatch(value -> !(value instanceof String || value instanceof Number || value instanceof GraphKey.Tuple)))
                                        throw new SQLException("Doris 返回了无效的最短路径邻接键");
                                    var parent = parents.get(new VertexKey(group.getKey(), GraphValue.sourceId(row.get(0))));
                                    if (parent == null) throw new SQLException("Doris 返回的邻接起点不属于当前前沿");
                                    var vertex = new GraphElements.Id(expansion.to(), row.get(1));
                                    var vertexKey = key(vertex);
                                    if (visited.putIfAbsent(vertexKey, depth + 1) != null) continue;
                                    if (visited.size() > limits.maxVisited())
                                        throw limit("访问顶点", limits.maxVisited());
                                    cancellation.observation().add(QueryObservation.Work.STATES, 1);
                                    var edge = new GraphElements.Id(expansion.relation().label(), row.get(2));
                                    visitedBudget.addRow(trace ? List.of(vertex.label(), vertex.value(), edge.label(), edge.value()) : List.of(vertex.label(), vertex.value()));
                                    boolean hit = vertexKey.equals(targetKey);
                                    if (hit) vertex = new GraphElements.Id(finishLabel, vertex.value());
                                    var state = new State(vertex, trace ? parent : null, trace ? edge : null, expansion.reverse(), depth + 1);
                                    if (hit) {
                                        layer.targetFound();
                                        return state;
                                    }
                                    next.add(state);
                                }
                            }
                        }
                    frontier = next;
                    layer.success();
                }
            }
            return null;
        }

        /**
         * 保留已完成的源端层次，从目标端加入反向前沿。两端各自只接受第一次到达的深度，
         * 完成当前层后选取最小相交距离，防止数据库返回顺序影响最短距离。
         */
        private State searchDistance(List<State> initial, Map<VertexKey, Integer> forward,
                GraphElements.Id target, Query.ResultBudget visitedBudget, VariablePath.Segment segment) throws SQLException {
            var backward = new HashMap<VertexKey, Integer>();
            backward.put(key(target), 0);
            int visitedCount = forward.size() + 1;
            if (visitedCount > limits.maxVisited()) throw limit("访问顶点", limits.maxVisited());
            visitedBudget.addRow(List.of(target.label(), target.value()));
            cancellation.observation().add(QueryObservation.Work.SEEDS, 1);
            cancellation.observation().add(QueryObservation.Work.STATES, 1);
            var left = new ArrayList<>(initial);
            var right = new ArrayList<State>();
            right.add(new State(target, null, null, false, 0));
            int leftDepth = left.getFirst().depth(), rightDepth = 0;
            int best = Integer.MAX_VALUE;
            while (!left.isEmpty() && !right.isEmpty() && (long) leftDepth + rightDepth < maxHops) {
                check();
                boolean fromStart = left.size() < right.size()
                        || left.size() == right.size() && leftDepth <= rightDepth;
                var frontier = fromStart ? left : right;
                var own = fromStart ? forward : backward;
                var other = fromStart ? backward : forward;
                int depth = (fromStart ? leftDepth : rightDepth) + 1;
                var groups = new LinkedHashMap<String, List<State>>();
                frontier.forEach(state -> groups.computeIfAbsent(schema.identityLabel(state.vertex.label()),
                        ignored -> new ArrayList<>()).add(state));
                var next = new ArrayList<State>();
                var layerBudget = new Query.ResultBudget(executionLimits);
                int neighbors = 0;
                cancellation.observation().add(QueryObservation.Work.LAYERS, 1);
                cancellation.observation().frontier(frontier.size());
                // depth记录两端已展开深度之和，与总跳数边界一致；sequence仍表示真实SQL读取顺序。
                try (var layer = cancellation.observation().layer(0, leftDepth + rightDepth + 1, frontier.size(), true)) {
                    for (var group : groups.entrySet()) {
                        var expansions = TraversalSql.expansions(schema, segment, group.getKey());
                        for (var scan : DistanceScan.group(expansions)) {
                            var states = group.getValue();
                            for (int offset = 0; offset < states.size(); offset += limits.batchSize()) {
                                check();
                                var batch = states.subList(offset, Math.min(offset + limits.batchSize(), states.size()));
                                var parents = new HashSet<VertexKey>();
                                batch.forEach(state -> parents.add(key(state.vertex)));
                                var ids = batch.stream().map(state -> state.vertex.value()).toList();
                                var rows = run(scan.neighbors(schema, ids, limits.maxNeighbors() - neighbors));
                                cancellation.observation().add(QueryObservation.Work.NEIGHBORS, rows.size());
                                neighbors += rows.size();
                                if (neighbors > limits.maxNeighbors()) throw limit("单层邻接记录", limits.maxNeighbors());
                                for (var row : rows) {
                                    check();
                                    layerBudget.addRow(row);
                                    if (row.size() != 2 || row.stream().anyMatch(value -> !(value instanceof String
                                            || value instanceof Number || value instanceof GraphKey.Tuple)))
                                        throw new SQLException("Doris 返回了无效的最短路径邻接键");
                                    if (!parents.contains(new VertexKey(group.getKey(), GraphValue.sourceId(row.get(0)))))
                                        throw new SQLException("Doris 返回的邻接起点不属于当前前沿");
                                    var vertex = new GraphElements.Id(scan.target(), row.get(1));
                                    var vertexKey = key(vertex);
                                    if (own.putIfAbsent(vertexKey, depth) != null) continue;
                                    cancellation.observation().add(QueryObservation.Work.STATES, 1);
                                    visitedBudget.addRow(List.of(vertex.label(), vertex.value()));
                                    Integer opposite = other.get(vertexKey);
                                    if (opposite != null) {
                                        long distance = (long) depth + opposite;
                                        if (distance <= maxHops) best = (int) Math.min(best, distance);
                                    } else {
                                        if (++visitedCount > limits.maxVisited()) throw limit("访问顶点", limits.maxVisited());
                                        next.add(new State(vertex, null, null, false, depth));
                                    }
                                }
                            }
                        }
                    }
                    if (fromStart) { left = next; leftDepth = depth; }
                    else { right = next; rightDepth = depth; }
                    layer.success();
                    // 未扩展路径的下界已不小于候选距离，此时结束才不依赖邻接行的返回顺序。
                    if (best != Integer.MAX_VALUE && (long) leftDepth + rightDepth >= best) {
                        layer.targetFound();
                        return new State(target, null, null, false, best);
                    }
                }
            }
            return best == Integer.MAX_VALUE ? null : new State(target, null, null, false, best);
        }

        private List<List<Object>> project(State tail, GraphElements.Id source, GraphElements.Id target) throws SQLException {
            var chain = new ArrayList<State>();
            boolean fullVertices = projections.stream().anyMatch(projection -> projection.value == Value.PATH || projection.value == Value.NODES);
            boolean fullEdges = projections.stream().anyMatch(projection -> projection.value == Value.PATH || projection.value == Value.RELATIONSHIPS);
            long minimumBytes = 0;
            if (trace && tail != null) for (var state = tail; state != null; state = state.parent) {
                check();
                chain.add(state);
                // 仅计算输出的保守下界，长路径在属性读取前即可失败；完整图值负载仍在组装后校验。
                if (fullVertices)
                    minimumBytes += identity(state.vertex).length() + GraphValue.sourceId(state.vertex.value()).length() + 32;
                if (fullEdges && state.edge != null)
                    minimumBytes += GraphValue.elementId(true, state.edge.label(), state.edge.value()).length()
                            + GraphValue.sourceId(state.edge.value()).length() + identity(state.parent.vertex).length() + identity(state.vertex).length() + 32;
                new Query.ResultBudget(executionLimits).checkRow(minimumBytes);
            }
            Collections.reverse(chain);
            var vertices = new LinkedHashMap<GraphElements.Key, GraphElements.Id>();
            var edges = new LinkedHashMap<GraphElements.Key, GraphElements.Id>();
            var properties = new LinkedHashMap<String, Set<String>>();
            var endpointProperties = new LinkedHashMap<GraphElements.Key, Set<String>>();
            for (var state : chain) {
                vertices.putIfAbsent(state.vertex.key(), state.vertex);
                if (fullVertices) requireAll(properties, state.vertex.label());
                if (state.edge != null) edges.putIfAbsent(state.edge.key(), state.edge);
            }
            for (var projection : projections) {
                boolean initial = projection.value == Value.START || projection.value == Value.START_PROPERTY;
                boolean finish = projection.value == Value.FINISH || projection.value == Value.FINISH_PROPERTY;
                if (!initial && !finish) continue;
                var id = initial ? source : target;
                vertices.putIfAbsent(id.key(), id);
                var needed = endpointProperties.computeIfAbsent(id.key(), key -> new LinkedHashSet<>());
                if (projection.property == null) needed.addAll(schema.vertices().get(id.label()).properties().keySet());
                else needed.add(projection.property);
                if (fullVertices) properties.computeIfAbsent(id.label(), label -> new LinkedHashSet<>()).addAll(needed);
            }
            var budget = new Query.ResultBudget(executionLimits);
            GraphElements.Runner backfill = query -> {
                try (var timing = cancellation.observation().backfill()) {
                    return run(query);
                }
            };
            Map<GraphElements.Key, GraphValue> loadedVertices;
            if (fullVertices)
                loadedVertices = GraphElements.read(schema, false, vertices.values(), limits.batchSize(), properties, budget, backfill);
            else {
                // 端点可以请求不同属性；不要因返回 a 的完整对象，就读取其他同标签路径点的大字段。
                loadedVertices = new HashMap<>();
                var groups = new LinkedHashMap<Set<String>, List<GraphElements.Id>>();
                endpointProperties.forEach((key, keys) -> groups.computeIfAbsent(Set.copyOf(keys), selection -> new ArrayList<>()).add(vertices.get(key)));
                for (var group : groups.entrySet()) {
                    var selection = new LinkedHashMap<String, Set<String>>();
                    group.getValue().forEach(id -> selection.put(id.label(), group.getKey()));
                    loadedVertices.putAll(GraphElements.read(schema, false, group.getValue(), limits.batchSize(), selection, budget, backfill));
                }
                var remaining = vertices.entrySet().stream().filter(entry -> !endpointProperties.containsKey(entry.getKey())).map(Map.Entry::getValue).toList();
                loadedVertices.putAll(GraphElements.read(schema, false, remaining, limits.batchSize(), Map.of(), budget, backfill));
            }
            var loadedEdges = GraphElements.read(schema, true, edges.values(), limits.batchSize(), fullEdges ? null : Map.of(), budget, backfill);
            var pathVertices = new ArrayList<GraphValue.Vertex>();
            var pathEdges = new ArrayList<GraphValue.Edge>();
            for (var state : chain) {
                check();
                pathVertices.add((GraphValue.Vertex) GraphElements.required(loadedVertices, state.vertex));
                if (state.edge == null) continue;
                var edge = (GraphValue.Edge) GraphElements.required(loadedEdges, state.edge);
                String a = identity(state.parent.vertex), b = identity(state.vertex);
                boolean matches = state.reverse ? edge.source().equals(b) && edge.target().equals(a) : edge.source().equals(a) && edge.target().equals(b);
                if (!matches) throw new SQLException("最短路径回填时边端点发生变化，请重试查询");
                pathEdges.add(edge);
            }
            GraphValue.Path path = tail != null && trace ? new GraphValue.Path(pathVertices, pathEdges) : null;
            var row = new ArrayList<Object>();
            for (var projection : projections) {
                check();
                row.add(switch (projection.value) {
                    case PATH -> path;
                    case NODES -> path == null ? null : path.vertices();
                    case RELATIONSHIPS -> path == null ? null : path.edges();
                    case LENGTH -> tail == null ? null : tail.depth;
                    case LEGACY_LENGTH -> tail == null ? -1 : tail.depth;
                    case START -> GraphElements.required(loadedVertices, source);
                    case FINISH -> GraphElements.required(loadedVertices, target);
                    case START_PROPERTY ->
                            ((GraphValue.Vertex) GraphElements.required(loadedVertices, source)).properties().get(projection.property);
                    case FINISH_PROPERTY ->
                            ((GraphValue.Vertex) GraphElements.required(loadedVertices, target)).properties().get(projection.property);
                });
            }
            new Query.ResultBudget(executionLimits).addRow(row);
            check();
            return List.of(row);
        }

        private void requireAll(Map<String, Set<String>> properties, String label) {
            properties.computeIfAbsent(label, key -> new LinkedHashSet<>()).addAll(schema.vertices().get(label).properties().keySet());
        }

        private void check() throws SQLException {
            cancellation.check();
            if (deadline - System.nanoTime() <= 0)
                throw new Query.ExecutionTimeout("最短路径查询超时", limits.timeoutMs());
        }

        private List<List<Object>> run(Compiler.Plan query) throws SQLException {
            check();
            long remaining = deadline - System.nanoTime();
            int seconds = (int) Math.max(1, TimeUnit.NANOSECONDS.toSeconds(Math.max(0, remaining - 1)) + 1);
            var rows = runner == null
                    ? Query.execute(db, query, Math.min(seconds, executionLimits.timeoutSeconds()), cancellation,
                            executionLimits)
                    : runner.run(query);
            check();
            return rows;
        }
    }

    private static Query.TraversalLimit limit(String kind, int value) {
        return new Query.TraversalLimit("最短路径" + kind + "超过预算 " + value, new QuerySummary.Limit(kind, value, null));
    }
}
