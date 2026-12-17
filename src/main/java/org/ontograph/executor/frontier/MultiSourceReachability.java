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

/** 请求内的多源分层搜索，只保留最短距离及一个稳定来源，不保存或枚举完整路径。 */
public final class MultiSourceReachability {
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
                                         GraphElements.Runner runner, QueryCancellation cancellation) throws SQLException {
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
                        for (int offset = 0; offset < group.getValue().size(); offset += limits.batchSize()) {
                            check(cancellation, deadline, limits);
                            var batch = group.getValue().subList(offset, Math.min(offset + limits.batchSize(), group.getValue().size()))
                                    .stream().map(state -> state.node.nativeKey).toList();
                            var rows = runner.run(ReachabilitySql.neighbors(schema, expansion, batch, limits.maxNeighbors() - neighbors));
                            var bufferBudget = new Query.ResultBudget(executionLimits);
                            for (var row : rows) {
                                check(cancellation, deadline, limits);
                                bufferBudget.addRow(List.of(GraphValue.sourceId(row.get(0)), GraphValue.sourceId(row.get(1))));
                                observation.add(Work.NEIGHBORS, 1);
                                if (++neighbors > limits.maxNeighbors())
                                    throw new Query.TraversalLimit("多起点影响范围单层邻接量超限",
                                            new QuerySummary.Limit("REACHABILITY_NEIGHBORS", limits.maxNeighbors(), (long) neighbors));
                                var parent = frontier.get(new Key(group.getKey(), GraphValue.sourceId(row.get(0))));
                                if (parent == null) throw new SQLException("邻接查询返回了不属于当前前沿的源键");
                                var node = new Node(schema.identityLabel(expansion.to()), row.get(1));
                                Key key = node.key();
                                if (visited.containsKey(key)) continue;
                                var previous = next.get(key);
                                if (previous == null) {
                                    visitedLimit(visited.size() + next.size() + 1, limits);
                                    var candidate = new State(node, depth + 1L, parent.sourceRank);
                                    candidateBudget.addRow(payload(candidate, scope));
                                    stateBudget.addRow(payload(candidate, scope));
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
            sorted.sort((left, right) -> {
                try {
                    check(cancellation, deadline, limits);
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
        var result = new ArrayList<List<Object>>();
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
