package org.ontograph.executor.frontier;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.TraversalSql;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation;
import org.ontograph.observability.QuerySummary;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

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

    private int segmentNode(int segment) {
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

    private record Key(String label, String id) {
    }

    private record Element(String label, Object id) {
        Key key() {
            return new Key(label, GraphValue.sourceId(id));
        }
    }

    private record State(Element vertex, State parent, Element edge, String direction, int depth) {
        boolean containsEdge(Element candidate) {
            Key key = candidate.key();
            for (var state = this; state.parent != null; state = state.parent)
                if (state.edge.key().equals(key)) return true;
            return false;
        }
    }

    private record Match(List<State> boundaries) {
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

    private record Trail(State tail, State stop) {
        List<Key> key() {
            var ids = new ArrayList<Key>();
            for (var state = tail; state != stop; state = state.parent) ids.add(state.edge.key());
            Collections.reverse(ids);
            return List.copyOf(ids);
        }
    }

    private record PathKey(List<Key> vertices, List<Key> edges) {
    }

    private record PatternPathKey(int pattern, PathKey path) {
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
    private final class Request {
        private final Connection db;
        private final QueryCancellation cancellation;
        private final Query.ExecutionLimits executionLimits;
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
            return finish(matches);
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

        private List<List<Object>> finish(List<Match> matches) throws SQLException {
            cancellation.observation().add(QueryObservation.Work.CANDIDATES, matches.size());
            var pathIds = new HashMap<PatternPathKey, Integer>();
            var paths = new ArrayList<Trail>();
            var trailIds = new HashMap<List<Key>, Integer>();
            var edgeTokens = new HashMap<Key, Integer>();
            var nodeTokens = new HashMap<Key, Integer>();
            var trails = new ArrayList<Trail>();
            var budget = new FinalBudget((long) result.parameters().size()
                    + listRules.stream().mapToLong(rule -> rule.evaluation.parameters().size()).sum());
            var parameters = budget.parameters;
            var relation = new FinalRelation(budget);
            for (var match : matches) {
                check();
                var fields = new ArrayList<String>();
                if (!listRules.isEmpty()) fields.add(relation.size() + " AS match_id");
                for (int p = 0; p < patterns.size(); p++) {
                    var tail = match.boundaries.get(patterns.get(p).lastNode());
                    // 同一模式按真实路径去重；跨模式保留各自标签投影，避免子标签路径被主标签覆盖。
                    var path = new Trail(tail, root(tail));
                    var key = new PatternPathKey(p, pathKey(tail));
                    Integer pathId = pathIds.get(key);
                    if (pathId == null) {
                        pathId = paths.size();
                        pathIds.put(key, pathId);
                        paths.add(path);
                    }
                    fields.add(pathId + " AS " + Compiler.pathField("path_id", p));
                    fields.add(tail.depth + " AS " + Compiler.pathField("hops", p));
                }
                for (int i = 0; i < match.boundaries.size(); i++) {
                    var vertex = match.boundaries.get(i).vertex;
                    String kind = schema.identityLabel(vertex.label);
                    var key = new Key(kind, GraphValue.sourceId(vertex.id));
                    int token = nodeTokens.computeIfAbsent(key, value -> nodeTokens.size());
                    fields.add(token + " AS node_token_" + i);
                    int selected = 0;
                    var types = nodeTypes.get(i);
                    // 每条候选只绑定所属身份标签的原生键；其他类型列为空，不能用统一字符串键代替。
                    for (int type = 0; type < types.size(); type++) {
                        boolean matchesType = schema.identityLabel(types.get(type)).equals(kind);
                        appendKey(fields, parameters, "node_" + i + "_" + type,
                                schema.vertices().get(types.get(type)).ids().size(), matchesType, vertex.id);
                        if (matchesType) selected++;
                    }
                    if (selected != 1) throw new SQLException("候选路径的边界标签与映射不一致");
                }
                for (int i = 0; i < segments.size(); i++) {
                    int left = segmentNode(i);
                    var end = match.boundaries.get(left + 1);
                    if (segments.get(i).variable) {
                        var trail = new Trail(end, match.boundaries.get(left));
                        var key = trail.key();
                        Integer trailId = trailIds.get(key);
                        if (trailId == null) {
                            trailId = trails.size();
                            trailIds.put(key, trailId);
                            trails.add(trail);
                        }
                        fields.add(trailId + " AS trail_" + i);
                    } else {
                        var edge = end.edge;
                        int token = edgeTokens.computeIfAbsent(edge.key(), key -> edgeTokens.size());
                        fields.add(token + " AS edge_token_" + i);
                        var relations = segments.get(i).relations;
                        for (int type = 0; type < relations.size(); type++) {
                            boolean selected = relations.get(type).label.equals(edge.label);
                            appendKey(fields, parameters, "edge_" + i + "_" + type,
                                    schema.edges().get(relations.get(type).label).ids().size(), selected, edge.id);
                        }
                    }
                }
                relation.add(fields, "");
            }
            if (relation.isEmpty()) emptyMatches(relation);
            var ctes = new ArrayList<String>();
            ctes.add(ident(matchTable) + " AS (" + relation.sql() + ")");
            var membershipTables = new HashSet<String>();
            for (var rule : listRules)
                if (membershipTables.add(rule.membershipTable))
                    ctes.add(ident(rule.membershipTable) + " AS (" + membership(rule.source, matches, pathIds, trailIds, budget) + ")");
            for (var rule : listRules) {
                ctes.add(ident(rule.resultTable) + " AS (" + rule.evaluation.sql() + ")");
                parameters.addAll(rule.evaluation.parameters());
            }
            parameters.addAll(result.parameters());
            var query = new Compiler.Plan("WITH " + String.join(",", ctes) + " " + result.sql(), parameters, result.shape());
            return materialize(run(query), paths, trails);
        }

        /**
         * 列表成员和候选共用绑定值/单元格预算，不能因量词增加而绕过原有护栏。
         */
        private final class FinalBudget {
            final List<Object> parameters = new ArrayList<>();
            final long reserved;
            long cells;

            FinalBudget(long reserved) {
                this.reserved = reserved;
                add(0);
            }

            void add(int width) {
                if ((long) parameters.size() + reserved > executionLimits.maxFinalParameters())
                    throw limit("最终 SQL 绑定值", executionLimits.maxFinalParameters());
                // 先比较剩余预算，避免累计值溢出；候选和全部量词列表共享同一计数。
                if (width > executionLimits.maxFinalCells() - cells)
                    throw limit("最终候选及列表单元格", executionLimits.maxFinalCells());
                cells += width;
            }
        }

        /** 候选/成员关系只有此处生成SELECT并计数，空结构也占用投影规模预算。 */
        private final class FinalRelation {
            private final FinalBudget budget;
            private final List<String> branches = new ArrayList<>();

            FinalRelation(FinalBudget budget) { this.budget = budget; }
            int size() { return branches.size(); }
            boolean isEmpty() { return branches.isEmpty(); }

            void add(List<String> fields, String suffix) {
                budget.add(fields.size());
                branches.add("SELECT " + String.join(",", fields) + suffix);
            }

            String sql() { return String.join(" UNION ALL ", branches); }
        }

        /**
         * 每个列表身份只展开一次，保留重复顶点的各位置，供 SINGLE 等量词按出现次数计数。
         */
        private String membership(ListSource source, List<Match> matches, Map<PatternPathKey, Integer> pathIds,
                                  Map<List<Key>, Integer> trailIds, FinalBudget budget) throws SQLException {
            var relation = new FinalRelation(budget);
            var seen = new HashSet<Integer>();
            var payload = new Query.ResultBudget(executionLimits);
            for (var match : matches) {
                check();
                Trail trail;
                Integer token;
                if (source.kind == ValueKind.PATH) {
                    var tail = match.boundaries.get(patterns.get(source.index).lastNode());
                    trail = new Trail(tail, root(tail));
                    token = pathIds.get(new PatternPathKey(source.index, pathKey(tail)));
                } else {
                    int left = segmentNode(source.index);
                    trail = new Trail(match.boundaries.get(left + 1), match.boundaries.get(left));
                    token = trailIds.get(trail.key());
                }
                if (token == null) throw new SQLException("列表引用了未定义的路径身份");
                if (!seen.add(token)) continue;
                for (var state = trail.tail; ; state = state.parent) {
                    check();
                    if (!source.vertices && state == trail.stop) break;
                    var element = source.vertices ? state.vertex : state.edge;
                    int selected = 0;
                    int ordinal = state.depth - trail.stop.depth - (source.vertices ? 0 : 1);
                    var fields = new ArrayList<>(List.of(token + " AS list_id", ordinal + " AS ordinal"));
                    for (int type = 0; type < source.labels.size(); type++) {
                        boolean belongs = source.labels.get(type).equals(element.label);
                        var mapping = (source.vertices ? schema.vertices() : schema.edges()).get(source.labels.get(type));
                        appendKey(fields, budget.parameters, "key_" + type, mapping.ids().size(), belongs, element.id);
                        if (belongs) selected++;
                    }
                    if (selected != 1) throw new SQLException("列表成员标签与映射不一致");
                    payload.addRow(List.of(element.label, element.id));
                    relation.add(fields, "");
                    if (state == trail.stop) break;
                }
            }
            if (relation.isEmpty()) {
                var fields = new ArrayList<>(List.of("0 AS list_id", "0 AS ordinal"));
                for (int type = 0; type < source.labels.size(); type++) {
                    var mapping = (source.vertices ? schema.vertices() : schema.edges()).get(source.labels.get(type));
                    appendKey(fields, budget.parameters, "key_" + type, mapping.ids().size(), false, null);
                }
                relation.add(fields, " WHERE 1=0");
            }
            return relation.sql();
        }

        /**
         * 每个类型独立占用原生分量列，计入最终绑定和单元格预算。
         */
        private void appendKey(List<String> fields, List<Object> parameters, String base, int width,
                               boolean selected, Object value) throws SQLException {
            for (int part = 0; part < width; part++)
                fields.add((selected ? "?" : "NULL") + " AS " + KeySql.field(base, part, width));
            if (selected) parameters.addAll(GraphKey.parts(value, width));
        }

        /**
         * 空输入仍提供有类型的键列，使 Doris 的空聚合返回 0/null，而非类型不明或直接丢失聚合行。
         */
        private void emptyMatches(FinalRelation relation) {
            var fields = new ArrayList<String>();
            if (!listRules.isEmpty()) fields.add("0 AS match_id");
            for (int p = 0; p < patterns.size(); p++) {
                fields.add("0 AS " + Compiler.pathField("path_id", p));
                fields.add("0 AS " + Compiler.pathField("hops", p));
            }
            var tables = new ArrayList<String>();
            for (int i = 0; i < nodeTypes.size(); i++) {
                fields.add("0 AS node_token_" + i);
                var types = nodeTypes.get(i);
                for (int type = 0; type < types.size(); type++) {
                    var vertex = schema.vertices().get(types.get(type));
                    String alias = "n" + i + "_" + type;
                    fields.addAll(KeySql.projections(KeySql.columns(alias, vertex.ids()), "node_" + i + "_" + type));
                    tables.add(ident(vertex.table()) + " " + alias);
                }
            }
            for (int i = 0; i < segments.size(); i++) {
                var segment = segments.get(i);
                if (segment.variable) fields.add("0 AS trail_" + i);
                else {
                    fields.add("0 AS edge_token_" + i);
                    for (int type = 0; type < segment.relations.size(); type++) {
                        var edge = schema.edges().get(segment.relations.get(type).label);
                        String alias = "e" + i + "_" + type;
                        fields.addAll(KeySql.projections(KeySql.columns(alias, edge.ids()), "edge_" + i + "_" + type));
                        tables.add(ident(edge.table()) + " " + alias);
                    }
                }
            }
            relation.add(fields, " FROM " + String.join(" CROSS JOIN ", tables) + " WHERE 1=0");
        }

        private List<List<Object>> materialize(List<List<Object>> rows, List<Trail> paths, List<Trail> trails) throws SQLException {
            if (valueColumns.isEmpty()) return rows;
            var vertexIds = new LinkedHashMap<Key, Element>();
            var edgeIds = new LinkedHashMap<Key, Element>();
            for (var row : rows)
                for (var column : valueColumns.entrySet()) {
                    var trail = indexed(row.get(column.getKey()), column.getValue() == ValueKind.PATH ? paths : trails);
                    boolean path = column.getValue() == ValueKind.PATH;
                    for (var state = trail.tail; ; state = state.parent) {
                        if (path) vertexIds.putIfAbsent(state.vertex.key(), state.vertex);
                        if (state == trail.stop) break;
                        edgeIds.putIfAbsent(state.edge.key(), state.edge);
                    }
                }
            var cacheBudget = new Query.ResultBudget(executionLimits);
            var vertices = elements(false, vertexIds.values(), cacheBudget);
            var edges = elements(true, edgeIds.values(), cacheBudget);
            var assembled = new ArrayList<List<Object>>();
            var resultBudget = new Query.ResultBudget(executionLimits);
            for (var row : rows) {
                check();
                var values = new ArrayList<>(row);
                for (var column : valueColumns.entrySet()) {
                    boolean path = column.getValue() == ValueKind.PATH;
                    var trail = indexed(row.get(column.getKey()), path ? paths : trails);
                    var pathEdges = new ArrayList<GraphValue.Edge>();
                    var pathVertices = new ArrayList<GraphValue.Vertex>();
                    for (var state = trail.tail; ; state = state.parent) {
                        if (path) pathVertices.add((GraphValue.Vertex) required(vertices, state.vertex));
                        if (state == trail.stop) break;
                        var edge = (GraphValue.Edge) required(edges, state.edge);
                        String a = identity(state.parent.vertex), b = identity(state.vertex);
                        boolean forward = edge.source().equals(a) && edge.target().equals(b);
                        boolean backward = edge.source().equals(b) && edge.target().equals(a);
                        if (!(state.direction.equals("OUT") ? forward : state.direction.equals("IN") ? backward : forward || backward))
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
            var requested = ids.stream().map(id -> new GraphElements.Id(id.label, id.id)).toList();
            var loaded = GraphElements.read(schema, edge, requested, limits.batchSize(), null, budget, query -> {
                try (var timing = cancellation.observation().backfill()) {
                    return run(query);
                }
            });
            var result = new HashMap<Key, GraphValue>();
            loaded.forEach((key, value) -> result.put(new Key(key.label(), key.id()), value));
            return result;
        }

        private void check() throws SQLTimeoutException, QueryCancellation.Cancelled {
            cancellation.check();
            if (deadline - System.nanoTime() <= 0)
                throw new Query.ExecutionTimeout("变长路径查询超时", limits.timeoutMs());
        }

        private List<List<Object>> run(Compiler.Plan query) throws SQLException {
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

    private String identity(Element element) {
        return GraphValue.elementId(false, schema.identityLabel(element.label), element.id);
    }

    private PathKey pathKey(State tail) {
        var vertices = new ArrayList<Key>();
        var edges = new ArrayList<Key>();
        for (var state = tail; state != null; state = state.parent) {
            vertices.add(new Key(schema.identityLabel(state.vertex.label), GraphValue.sourceId(state.vertex.id)));
            if (state.edge != null) edges.add(state.edge.key());
        }
        return new PathKey(List.copyOf(vertices), List.copyOf(edges));
    }

    private static State root(State state) {
        while (state.parent != null) state = state.parent;
        return state;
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

    private static Query.TraversalLimit limit(String kind, long limit) {
        return new Query.TraversalLimit("变长路径" + kind + "超过预算 " + limit, new QuerySummary.Limit(kind, limit, null));
    }
}
