package org.ontograph.executor.frontier;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.TraversalSql;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation;
import org.ontograph.observability.QuerySummary;
import org.ontograph.planner.Compiler;


/**
 * 有界模式组合的分段 Frontier。同一 MATCH 的固定/变长段与模式共享用边历史。
 * 各段边界保留原生 JDBC 键，最终条件、投影、聚合与分页统一交给 Doris。
 */
public record VariablePath(Schema schema, List<List<String>> nodeTypes, List<Segment> segments, List<Pattern> patterns,
                           Map<Integer, Integer> sharedNodes, Map<Integer, Integer> sharedEdges,
                           List<ListRule> listRules, Compiler.Plan result,
                           String matchTable, Map<Integer, ValueKind> valueColumns,
                           TraversalLimits limits, int returnLimit) implements Compiler.TraversalExecution {
    public enum ValueKind {PATH, EDGES}

    public record ListSource(ValueKind kind, int index, boolean vertices, List<String> labels) {
        public ListSource {
            labels = List.copyOf(labels);
        }
    }

    public record ListRule(String membershipTable, String resultTable, ListSource source, Compiler.Plan evaluation) {
    }

    /**
     * 模式独立保存路径根，clause 规定逗号模式之间共享的用边历史。
     */
    public record Pattern(int nodeStart, int segmentStart, int nodeCount, int clause, Compiler.Plan seeds) {
        int lastNode() {
            return nodeStart + nodeCount - 1;
        }

        int segmentEnd() {
            return segmentStart + nodeCount - 1;
        }
    }

    // 保留单模式计划的种子检查入口，多模式执行由 patterns 顺序驱动。
    public Compiler.Plan seeds() {
        return patterns.getFirst().seeds;
    }

    int segmentNode(int segment) {
        for (var pattern : patterns)
            if (segment >= pattern.segmentStart && segment < pattern.segmentEnd())
                return pattern.nodeStart + segment - pattern.segmentStart;
        throw new IllegalStateException("关系段不属于任何模式");
    }

    public record Filter(String column, Object value) {
    }

    public record Relation(String label, List<Filter> filters, boolean eligible) {
        public Relation {
            filters = List.copyOf(filters);
        }
    }

    public record Segment(String from, String to, List<Relation> relations, String direction, int minHops, int maxHops,
                          boolean variable) {
        public Segment {
            relations = List.copyOf(relations);
        }
    }

    public record Expansion(String from, String to, Relation relation, boolean reverse, boolean omitLoops) {
    }

    record Key(String label, String id) {
    }

    record Element(String label, Object id) {
        Key key() {
            return new Key(label, GraphValue.sourceId(id));
        }
    }

    record State(Element vertex, State parent, Element edge, String direction, int depth) {
        boolean containsEdge(Element candidate) {
            Key key = candidate.key();
            for (var state = this; state.parent != null; state = state.parent)
                if (state.edge.key().equals(key)) return true;
            return false;
        }
    }

    record Match(List<State> boundaries) {
        State tail() {
            return boundaries.getLast();
        }

        Match append(State state) {
            var copy = new ArrayList<>(boundaries);
            copy.add(state);
            return new Match(List.copyOf(copy));
        }
    }

    private record Walk(Match prefix, State state) {
    }

    private record Step(Element target, Element edge, String direction) {
    }

    record Trail(State tail, State stop) {
        List<Key> key() {
            var ids = new ArrayList<Key>();
            for (var state = tail; state != stop; state = state.parent) ids.add(state.edge.key());
            Collections.reverse(ids);
            return List.copyOf(ids);
        }
    }

    public VariablePath {
        nodeTypes = nodeTypes.stream().map(List::copyOf).toList();
        segments = List.copyOf(segments);
        patterns = List.copyOf(patterns);
        sharedNodes = Map.copyOf(sharedNodes);
        sharedEdges = Map.copyOf(sharedEdges);
        listRules = List.copyOf(listRules);
        valueColumns = Map.copyOf(valueColumns);
    }

    public List<List<Object>> execute(Connection db, QueryCancellation cancellation,
            Query.ExecutionLimits executionLimits) throws SQLException {
        cancellation.check();
        if (returnLimit == 0) return List.of();
        var request = new Request(db, cancellation, executionLimits);
        return request.execute();
    }

    /**
     * 所有阶段共享期限与状态预算；实例仅属于当前请求，不在服务间共享可变状态。
     */
    final class Request {
        private final Connection db;
        final QueryCancellation cancellation;
        final Query.ExecutionLimits executionLimits;
        private final long deadline;
        private final Query.ResultBudget stateBudget;
        private final Query.ResultBudget boundaryBudget;
        // 只复用当前请求已完整读取的邻接；Expansion包含类型、方向、端点映射和属性过滤。
        private final Map<Expansion, Map<Key, List<List<Object>>>> adjacencyCache = new HashMap<>();
        private final Query.ResultBudget adjacencyCacheBudget;
        private boolean cacheAdjacency = true;
        private int cachedAdjacencyItems;
        private int states;
        private int seedCount;

        Request(Connection db, QueryCancellation cancellation, Query.ExecutionLimits executionLimits) {
            this.db = db;
            this.cancellation = cancellation;
            this.executionLimits = Objects.requireNonNull(executionLimits);
            stateBudget = new Query.ResultBudget(executionLimits);
            boundaryBudget = new Query.ResultBudget(executionLimits);
            adjacencyCacheBudget = new Query.ResultBudget(executionLimits);
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
        }

        List<List<Object>> execute() throws SQLException {
            var matches = new ArrayList<Match>();
            matches.add(new Match(List.of()));
            for (int p = 0; p < patterns.size(); p++) {
                var pattern = patterns.get(p);
                matches = startPattern(matches, pattern);
                for (int segment = pattern.segmentStart; segment < pattern.segmentEnd() && !matches.isEmpty(); segment++)
                    matches = expand(matches, segment, pattern, p == patterns.size() - 1 && segment == pattern.segmentEnd() - 1);
                if (matches.isEmpty()) break;
                int maximum = p == patterns.size() - 1 ? limits.maxMatches() : limits.maxFrontier();
                if (matches.size() > maximum) throw limit("模式组合候选", maximum);
            }
            check();
            cancellation.observation().add(QueryObservation.Work.CANDIDATES, matches.size());
            var candidates = new PathCandidateSql(VariablePath.this, this).build(matches);
            var rows = run(candidates.query());
            return new PathBackfill(VariablePath.this, this).materialize(rows, candidates.paths(), candidates.trails());
        }

        /**
         * 已绑定的共享起点直接复用原生键；独立起点只扫描一次，种子预算跨模式累计。
         */
        private ArrayList<Match> startPattern(List<Match> input, Pattern pattern) throws SQLException {
            var result = new ArrayList<Match>();
            Integer shared = sharedNodes.get(pattern.nodeStart);
            var roots = new ArrayList<Element>();
            if (shared == null) {
                var seedRows = run(pattern.seeds);
                cancellation.observation().add(QueryObservation.Work.SEEDS, seedRows.size());
                seedCount += seedRows.size();
                if (seedCount > limits.maxSeeds()) throw limit("起点", limits.maxSeeds());
                var types = nodeTypes.get(pattern.nodeStart);
                for (var row : seedRows) {
                    String label;
                    Object id;
                    if (types.size() == 1) {
                        label = types.getFirst();
                        id = row.getFirst();
                    } else {
                        if (!(row.getFirst() instanceof String kind) || !types.contains(kind))
                            throw new SQLException("Doris 返回了未定义的起点标签");
                        label = kind;
                        id = row.get(types.indexOf(label) + 1);
                    }
                    if (id == null) throw new SQLException("Doris 返回了空的起点键");
                    roots.add(new Element(label, id));
                }
            }
            for (var prefix : input) {
                check();
                var candidates = roots;
                if (shared != null) {
                    var bound = prefix.boundaries.get(shared).vertex;
                    candidates = new ArrayList<>();
                    for (String label : nodeTypes.get(pattern.nodeStart))
                        if (schema.identityLabel(label).equals(schema.identityLabel(bound.label)))
                            candidates.add(new Element(label, bound.id));
                }
                for (var vertex : candidates) {
                    if (result.size() >= limits.maxFrontier()) throw limit("模式起点前沿", limits.maxFrontier());
                    var match = prefix.append(state(vertex, null, null, "OUT"));
                    boundaryBudget.addRow(match.boundaries.stream().map(state -> state.vertex.id).toList());
                    result.add(match);
                }
            }
            cancellation.observation().frontier(result.size());
            return result;
        }

        private boolean matchesSharedNode(Match prefix, State tail, int node) {
            Integer bound = sharedNodes.get(node);
            if (bound == null) return true;
            var prior = prefix.boundaries.get(bound).vertex;
            return schema.identityLabel(prior.label).equals(schema.identityLabel(tail.vertex.label))
                    && GraphValue.sourceId(prior.id).equals(GraphValue.sourceId(tail.vertex.id));
        }

        private boolean matchesSharedEdge(Match prefix, State tail, int segment) {
            Integer bound = sharedEdges.get(segment);
            if (bound == null) return true;
            int left = segmentNode(bound);
            return new Trail(tail, prefix.tail()).key().equals(
                    new Trail(prefix.boundaries.get(left + 1), prefix.boundaries.get(left)).key());
        }

        private boolean usedInOtherPatterns(Match prefix, Element edge, Pattern current) {
            for (var prior : patterns) {
                if (prior.nodeStart >= current.nodeStart) break;
                if (prior.clause == current.clause && prefix.boundaries.get(prior.lastNode()).containsEdge(edge))
                    return true;
            }
            return false;
        }

        private State state(Element vertex, State parent, Element edge, String direction) {
            if (++states > limits.maxStates()) throw limit("累计路径状态", limits.maxStates());
            stateBudget.addRow(List.of(vertex.label, vertex.id, edge == null ? "" : edge.label, edge == null ? "" : edge.id));
            cancellation.observation().add(QueryObservation.Work.STATES, 1);
            return new State(vertex, parent, edge, direction, parent == null ? 0 : parent.depth + 1);
        }

        private void accept(List<Match> result, Match prefix, State tail, boolean last, int segment) {
            if (!matchesSharedNode(prefix, tail, segmentNode(segment) + 1) || !matchesSharedEdge(prefix, tail, segment))
                return;
            int maximum = last ? limits.maxMatches() : limits.maxFrontier();
            if (result.size() >= maximum) throw limit(last ? "候选命中路径" : "段间路径前沿", maximum);
            var match = prefix.append(tail);
            boundaryBudget.addRow(match.boundaries.stream().map(state -> state.vertex.id).toList());
            result.add(match);
        }

        private ArrayList<Match> expand(List<Match> input, int segmentIndex, Pattern pattern, boolean last) throws SQLException {
            var segment = segments.get(segmentIndex);
            var completed = new ArrayList<Match>();
            var frontier = new ArrayList<Walk>();
            for (var prefix : input) {
                frontier.add(new Walk(prefix, prefix.tail()));
                if (segment.minHops == 0 && endpointMatches(prefix.tail(), segment))
                    accept(completed, prefix, prefix.tail(), last, segmentIndex);
            }
            for (int depth = 1; depth <= segment.maxHops && !frontier.isEmpty(); depth++) {
                check();
                cancellation.observation().add(QueryObservation.Work.LAYERS, 1);
                cancellation.observation().frontier(frontier.size());
                // 只合并邻接读取，不能合并到达同一顶点的不同路径或不同段切分。
                var vertices = new LinkedHashMap<String, LinkedHashMap<String, Object>>();
                for (var walk : frontier) {
                    var vertex = walk.state.vertex;
                    vertices.computeIfAbsent(schema.identityLabel(vertex.label), key -> new LinkedHashMap<>())
                            .putIfAbsent(GraphValue.sourceId(vertex.id), vertex.id);
                }
                try (var layer = cancellation.observation().layer(segmentIndex, depth,
                        vertices.values().stream().mapToLong(Map::size).sum(), false)) {
                    var adjacency = new HashMap<Key, List<Step>>();
                    var layerBudget = new Query.ResultBudget(executionLimits);
                    int neighbors = 0;
                    for (var group : vertices.entrySet()) {
                        var ids = new ArrayList<>(group.getValue().values());
                        for (var expansion : expansions(segment, group.getKey())) {
                            for (int offset = 0; offset < ids.size(); offset += limits.batchSize()) {
                                var batch = ids.subList(offset, Math.min(offset + limits.batchSize(), ids.size()));
                                var neighborRows = neighbors(expansion, batch);
                                cancellation.observation().add(QueryObservation.Work.NEIGHBORS, neighborRows.size());
                                for (var row : neighborRows) {
                                    if (++neighbors > limits.maxFrontier())
                                        throw limit("单层邻接记录", limits.maxFrontier());
                                    layerBudget.addRow(row);
                                    var source = new Key(group.getKey(), GraphValue.sourceId(row.getFirst()));
                                    var step = new Step(new Element(expansion.to, row.get(1)),
                                            new Element(expansion.relation.label, row.get(2)), expansion.reverse ? "IN" : "OUT");
                                    adjacency.computeIfAbsent(source, key -> new ArrayList<>()).add(step);
                                }
                            }
                        }
                    }
                    var next = new ArrayList<Walk>();
                    for (var walk : frontier) {
                        check();
                        var vertex = walk.state.vertex;
                        var key = new Key(schema.identityLabel(vertex.label), GraphValue.sourceId(vertex.id));
                        for (var step : adjacency.getOrDefault(key, List.of())) {
                            if (walk.state.containsEdge(step.edge) || usedInOtherPatterns(walk.prefix, step.edge, pattern))
                                continue;
                            var extension = state(step.target, walk.state, step.edge, step.direction);
                            if (depth >= segment.minHops && endpointMatches(extension, segment))
                                accept(completed, walk.prefix, extension, last, segmentIndex);
                            if (depth < segment.maxHops) {
                                if (next.size() >= limits.maxFrontier())
                                    throw limit("单层路径前沿", limits.maxFrontier());
                                next.add(new Walk(walk.prefix, extension));
                            }
                        }
                    }
                    frontier = next;
                    layer.success();
                }
            }
            return completed;
        }

        /**
         * 按完整源键缓存一跳邻接，包括空邻接；不缓存路径，平行边和不同模式的用边历史仍分别处理。
         * 缓存命中也进入原层邻接/字节预算，不能靠复用数据绕过遍历上限。
         */
        private List<List<Object>> neighbors(Expansion expansion, List<Object> batch) throws SQLException {
            check();
            if (!cacheAdjacency) return run(VariablePath.this.neighbors(expansion, batch));
            String kind = schema.identityLabel(expansion.from);
            var cached = adjacencyCache.computeIfAbsent(expansion, ignored -> new HashMap<>());
            var rows = new ArrayList<List<Object>>();
            var missing = new ArrayList<Object>();
            for (Object id : batch) {
                var known = cached.get(new Key(kind, GraphValue.sourceId(id)));
                if (known == null) missing.add(id);
                else rows.addAll(known);
            }
            if (missing.isEmpty()) return rows;
            var loaded = run(VariablePath.this.neighbors(expansion, missing));
            rows.addAll(loaded);
            // 超限批次交给原层预算报错；不为一定失败的结果构建缓存。
            if (loaded.size() > limits.maxFrontier()) return rows;
            // 字节估算不能限制小键的Java对象数量；缓存键和邻接行另受既有状态数上限保护。
            long additional = (long) missing.size() + loaded.size();
            if (additional > limits.maxStates() - cachedAdjacencyItems) {
                disableAdjacencyCache();
                return rows;
            }
            var fresh = new LinkedHashMap<Key, List<List<Object>>>();
            for (Object id : missing) fresh.put(new Key(kind, GraphValue.sourceId(id)), new ArrayList<>());
            for (var row : loaded) {
                if (row.size() != 3 || row.stream().anyMatch(Objects::isNull))
                    throw new SQLException("Doris 返回了无效的Frontier邻接键");
                var target = fresh.get(new Key(kind, GraphValue.sourceId(row.getFirst())));
                if (target == null) throw new SQLException("Doris 返回的邻接起点不属于当前前沿");
                target.add(row);
            }
            try {
                // 空邻接也按完整源键计费，避免大量无边顶点造成无界的负缓存。
                for (Object id : missing) adjacencyCacheBudget.addRow(List.of(kind, id));
                for (var row : loaded) adjacencyCacheBudget.addRow(row);
                fresh.forEach((key, value) -> cached.put(key, List.copyOf(value)));
                cachedAdjacencyItems += (int) additional;
            } catch (Query.ResultLimit full) {
                // 缓存只是优化；容量不足时退回原始读取，不把缓存容量变成新的查询失败条件。
                disableAdjacencyCache();
            }
            return rows;
        }

        private void disableAdjacencyCache() {
            adjacencyCache.clear();
            cacheAdjacency = false;
        }

        void check() throws SQLTimeoutException, QueryCancellation.Cancelled {
            cancellation.check();
            if (deadline - System.nanoTime() <= 0)
                throw new Query.ExecutionTimeout("变长路径查询超时", limits.timeoutMs());
        }

        List<List<Object>> run(Compiler.Plan query) throws SQLException {
            check();
            long remaining = deadline - System.nanoTime();
            int seconds = (int) Math.max(1, TimeUnit.NANOSECONDS.toSeconds(Math.max(0, remaining - 1)) + 1);
            var rows = Query.execute(db, query, Math.min(seconds, executionLimits.timeoutSeconds()),
                    cancellation, executionLimits);
            check();
            return rows;
        }
    }

    private boolean endpointMatches(State state, Segment segment) {
        return segment.to == null || schema.identityLabel(state.vertex.label).equals(schema.identityLabel(segment.to));
    }

    List<Expansion> expansions(Segment segment, String kind) {
        return TraversalSql.expansions(schema, segment, kind);
    }

    /**
     * 按关系类型和实际方向读取，保留平行边和原生 JDBC 键。
     */
    Compiler.Plan neighbors(Expansion expansion, List<Object> batch) {
        return TraversalSql.neighbors(schema, expansion, batch, limits.maxFrontier(), false);
    }

    static Query.TraversalLimit limit(String kind, long limit) {
        return new Query.TraversalLimit("变长路径" + kind + "超过预算 " + limit, new QuerySummary.Limit(kind, limit, null));
    }
}
