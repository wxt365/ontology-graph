package org.ontograph.executor.frontier;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ReachabilitySql;
import org.ontograph.executor.sql.TraversalSql;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation.Work;
import org.ontograph.observability.QuerySummary;
import org.ontograph.planner.Compiler;

/** 请求内的多源分层搜索，只保留最短距离及一个稳定来源，不保存或枚举完整路径。 */
public final class MultiSourceReachability {
    /** 仅深层、单类型、同域整数键尝试预取，避免短查询承担全关系投影开销。 */
    private static final int PROJECTION_MIN_HOPS = 16;
    private static final int PROJECTION_MAX_PAIRS = 65_536;
    // 两个有符号long、行边界和索引引用的保守负载估算。
    private static final int PAIR_BYTES = 96;
    /** 排序比较只访问内存，每 64 次复核总期限，排序前后和输出每行仍单独检查。 */
    private static final int SORT_CHECK_INTERVAL = 64;

    private MultiSourceReachability() {
    }

    /** 身份相等性独立于JDBC数值包装类，原生键仍保留给后续SQL绑定。 */
    public record Key(String identity, String value) {
    }

    public static final class Node {
        private final String identity;
        private final Object nativeKey;
        private final Key key;
        private final String localElementId;

        public Node(String identity, Object nativeKey) {
            this.identity = identity;
            this.nativeKey = nativeKey;
            this.key = new Key(identity, GraphValue.sourceId(nativeKey));
            this.localElementId = GraphValue.elementId(false, identity, nativeKey);
        }

        public Key key() {
            return key;
        }

        public String elementId(String scope) {
            return scope + localElementId;
        }
    }

    private record State(Node node, long distance, int sourceRank) {
    }

    /** 截止时间由取得共享额度后的调用方创建，种子校验与本搜索不得各自重置。 */
    public static void check(QueryCancellation cancellation, long deadline, ReachabilityLimits limits) throws SQLException {
        cancellation.check();
        if (deadline - System.nanoTime() <= 0)
            throw new Query.ExecutionTimeout("多起点影响范围总期限已耗尽", limits.timeoutMs());
    }

    public static List<List<Object>> read(Schema schema, String scope, List<Node> sources,
                                         VariablePath.Segment segment, ReachabilityLimits limits, int maxRows,
                                         Query.ExecutionLimits executionLimits, long deadline,
                                         GraphElements.Runner runner, QueryCancellation cancellation,
                                         Map<String, Map<String, String>> columns) throws SQLException {
        check(cancellation, deadline, limits);
        var ordered = sources.stream().sorted(Comparator.comparing(node -> node.localElementId)).toList();
        var sourceIds = ordered.stream().map(node -> node.elementId(scope)).toList();
        var visited = new LinkedHashMap<Key, State>();
        var stateBudget = new Query.ResultBudget(executionLimits);
        for (int i = 0; i < ordered.size(); i++) {
            Node node = ordered.get(i);
            if (visited.containsKey(node.key())) continue;
            visitedLimit(visited.size() + 1, limits);
            var state = new State(node, 0L, i);
            stateBudget.addRow(payload(state, scope));
            visited.put(node.key(), state);
        }
        var observation = cancellation.observation();
        observation.add(Work.SEEDS, visited.size());
        observation.add(Work.STATES, visited.size());
        var frontier = new LinkedHashMap<>(visited);
        var projection = project(schema, segment, columns, limits, executionLimits, runner, cancellation, deadline);
        for (int depth = 0; depth < segment.maxHops() && !frontier.isEmpty(); depth++) {
            check(cancellation, deadline, limits);
            observation.frontier(frontier.size());
            observation.add(Work.LAYERS, 1);
            try (var layer = observation.layer(0, depth + 1, frontier.size(), true)) {
                var next = new LinkedHashMap<Key, State>();
                var candidateBudget = new Query.ResultBudget(executionLimits);
                var groups = new LinkedHashMap<String, List<State>>();
                for (var state : frontier.values())
                    groups.computeIfAbsent(state.node.identity, ignored -> new ArrayList<>()).add(state);
                int neighbors = 0;
                for (var group : groups.entrySet()) {
                    for (var expansion : TraversalSql.expansions(schema, segment, group.getKey())) {
                        var edge = schema.edges().get(expansion.relation().label());
                        boolean incident = segment.direction().equals("BOTH") && edge.from().equals(edge.to())
                                && integerPair(edge, columns);
                        if (incident && expansion.reverse()) continue;
                        for (int offset = 0; offset < group.getValue().size(); offset += limits.batchSize()) {
                            check(cancellation, deadline, limits);
                            var batch = group.getValue().subList(offset, Math.min(offset + limits.batchSize(), group.getValue().size()))
                                    .stream().map(state -> state.node.nativeKey).toList();
                            int remaining = limits.maxNeighbors() - neighbors;
                            List<List<Object>> rows;
                            if (incident) {
                                var pairs = runner.run(ReachabilitySql.incident(schema, expansion, batch, remaining));
                                rows = orient(pairs, batch, remaining, cancellation, deadline, limits);
                            } else if (projection != null) rows = projectedBatch(projection, batch);
                            else {
                                var plan = ReachabilitySql.neighbors(schema, expansion, batch, remaining);
                                rows = !edge.from().equals(edge.to()) && integerPair(edge, columns)
                                        ? readIntegerPairs(plan, remaining, runner, executionLimits, cancellation, deadline, limits)
                                        : runner.run(plan);
                            }
                            var bufferBudget = new Query.ResultBudget(executionLimits);
                            for (var row : rows) {
                                check(cancellation, deadline, limits);
                                String source = GraphValue.sourceId(row.get(0));
                                String target = GraphValue.sourceId(row.get(1));
                                bufferBudget.addRow(List.of(source, target));
                                observation.add(Work.NEIGHBORS, 1);
                                if (++neighbors > limits.maxNeighbors())
                                    throw new Query.TraversalLimit("多起点影响范围单层邻接量超限",
                                            new QuerySummary.Limit("REACHABILITY_NEIGHBORS", limits.maxNeighbors(), (long) neighbors));
                                var parent = frontier.get(new Key(group.getKey(), source));
                                if (parent == null) throw new SQLException("邻接查询返回了不属于当前前沿的源键");
                                String identity = schema.identityLabel(expansion.to());
                                Key key = new Key(identity, target);
                                if (visited.containsKey(key)) continue;
                                var previous = next.get(key);
                                if (previous == null) {
                                    visitedLimit(visited.size() + next.size() + 1, limits);
                                    var node = new Node(identity, row.get(1));
                                    var candidate = new State(node, depth + 1L, parent.sourceRank);
                                    candidateBudget.addRow(payload(candidate, scope), stateBudget);
                                    next.put(key, candidate);
                                    observation.add(Work.CANDIDATES, 1);
                                } else if (parent.sourceRank < previous.sourceRank) {
                                    next.put(key, new State(previous.node, previous.distance, parent.sourceRank));
                                }
                            }
                        }
                    }
                }
                // 必须等全层读完再提交；较晚批次到达的更小来源仍然能够胜出。
                visited.putAll(next);
                observation.add(Work.STATES, next.size());
                frontier = next;
                layer.success();
            }
        }
        check(cancellation, deadline, limits);
        if (visited.size() > maxRows)
            throw new Query.ResultLimit("多起点影响范围完整结果超过行数上限",
                    new QuerySummary.Limit("RESULT_ROWS", maxRows, (long) visited.size()));
        var sorted = new ArrayList<>(visited.values());
        try {
            var comparisons = new int[1];
            sorted.sort((left, right) -> {
                try {
                    cancellation.check();
                    if (++comparisons[0] % SORT_CHECK_INTERVAL == 0) check(cancellation, deadline, limits);
                } catch (SQLException error) {
                    throw new OrderingAborted(error);
                }
                int distance = Long.compare(left.distance, right.distance);
                // 同图scope前缀相同，缓存的本地身份顺序与完整规范身份相同，避免排序时反复编码。
                return distance != 0 ? distance : left.node.localElementId.compareTo(right.node.localElementId);
            });
        } catch (OrderingAborted error) {
            throw error.failure;
        }
        check(cancellation, deadline, limits);
        var result = new ArrayList<List<Object>>(sorted.size());
        var outputBudget = new Query.ResultBudget(executionLimits);
        for (var state : sorted) {
            check(cancellation, deadline, limits);
            List<Object> row = List.of(state.node.elementId(scope), state.distance, sourceIds.get(state.sourceRank));
            outputBudget.addRow(row);
            result.add(row);
        }
        check(cancellation, deadline, limits);
        return List.copyOf(result);
    }

    /** 预取只替换取邻接的方式，仍逐层核对邻接、访问量、距离和来源竞争。 */
    private static Map<String, List<List<Object>>> project(Schema schema, VariablePath.Segment segment,
            Map<String, Map<String, String>> columns, ReachabilityLimits limits, Query.ExecutionLimits bytes,
            GraphElements.Runner runner, QueryCancellation cancellation, long deadline) throws SQLException {
        if (segment.maxHops() < PROJECTION_MIN_HOPS || segment.relations().size() != 1
                || segment.direction().equals("BOTH") || bytes.maxRowBytes() < PAIR_BYTES) return null;
        var relation = segment.relations().getFirst();
        var edge = schema.edges().get(relation.label());
        if (!relation.eligible() || !edge.from().equals(edge.to()) || !integerPair(edge, columns)) return null;
        int maximum = (int) Math.min(Math.min(PROJECTION_MAX_PAIRS, limits.maxNeighbors()),
                bytes.maxResultBytes() / PAIR_BYTES - 1);
        if (maximum < limits.batchSize()) return null;
        var expansion = TraversalSql.expansions(schema, segment, schema.identityLabel(edge.from())).getFirst();
        var plan = ReachabilitySql.projection(schema, expansion, maximum);
        var pairs = readIntegerPairs(plan, maximum, runner, bytes, cancellation, deadline, limits);
        if (pairs.size() > maximum) return null;
        var index = new HashMap<String, List<List<Object>>>();
        for (var pair : pairs) {
            check(cancellation, deadline, limits);
            index.computeIfAbsent(GraphValue.sourceId(pair.getFirst()), key -> new ArrayList<>()).add(pair);
        }
        return index;
    }

    private static boolean integerPair(Schema.Mapping edge, Map<String, Map<String, String>> columns) {
        if (edge.sources().size() != 1 || edge.targets().size() != 1) return false;
        var types = columns.get(edge.source().key());
        return types != null && signedInteger(types.get(edge.sources().getFirst()))
                && signedInteger(types.get(edge.targets().getFirst()));
    }

    private static boolean signedInteger(String type) {
        return type != null && type.toLowerCase(Locale.ROOT).matches("(tinyint|smallint|int|bigint)(\\(\\d+\\))?");
    }

    private static List<List<Object>> readIntegerPairs(Compiler.Plan plan, int maximum, GraphElements.Runner runner,
            Query.ExecutionLimits bytes, QueryCancellation cancellation, long deadline, ReachabilityLimits limits)
            throws SQLException {
        if (!IntegerPairBatch.fits(maximum, bytes)) return runner.run(plan);
        var batches = runner.run(ReachabilitySql.integerBatches(plan));
        var result = new ArrayList<List<Object>>();
        var budget = new Query.ResultBudget(bytes);
        for (var batch : batches) {
            check(cancellation, deadline, limits);
            IntegerPairBatch.append(batch, result, maximum + 1, budget);
        }
        check(cancellation, deadline, limits);
        return result;
    }

    /** 两个端点都在本批时贡献两个方向，跨批时只计本批方向，和分开查询相同。 */
    private static List<List<Object>> orient(List<List<Object>> pairs, List<Object> batch, int remaining,
            QueryCancellation cancellation, long deadline, ReachabilityLimits limits) throws SQLException {
        var keys = new HashSet<String>();
        for (var key : batch) keys.add(GraphValue.sourceId(key));
        var result = new ArrayList<List<Object>>();
        for (var pair : pairs) {
            check(cancellation, deadline, limits);
            String a = GraphValue.sourceId(pair.getFirst()), b = GraphValue.sourceId(pair.getLast());
            if (keys.contains(a)) result.add(pair);
            if (!a.equals(b) && keys.contains(b)) result.add(List.of(pair.getLast(), pair.getFirst()));
            if (result.size() > remaining) break;
        }
        return result;
    }

    private static List<List<Object>> projectedBatch(Map<String, List<List<Object>>> projection, List<Object> batch) {
        var result = new ArrayList<List<Object>>();
        for (var key : batch) result.addAll(projection.getOrDefault(GraphValue.sourceId(key), List.of()));
        return result;
    }

    /** Comparator不声明受检异常，排序退出后恢复原超时/取消类型。 */
    private static final class OrderingAborted extends RuntimeException {
        private final SQLException failure;

        private OrderingAborted(SQLException failure) {
            super(failure);
            this.failure = failure;
        }
    }

    private static List<Object> payload(State state, String scope) {
        return List.of(state.node.identity, state.node.key().value, state.node.elementId(scope), state.distance, state.sourceRank);
    }

    private static void visitedLimit(int count, ReachabilityLimits limits) {
        if (count > limits.maxVisited())
            throw new Query.TraversalLimit("多起点影响范围访问顶点数超限",
                    new QuerySummary.Limit("REACHABILITY_VISITED", limits.maxVisited(), (long) count));
    }
}
