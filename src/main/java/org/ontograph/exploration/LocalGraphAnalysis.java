package org.ontograph.exploration;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.analysis.AnalysisScope;
import org.ontograph.executor.analysis.DependencyAnalysis;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.LocalGraphSql;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.observability.QueryObservation.Work;
import org.ontograph.planner.LocalGraphProcedures;

/** 原生键定位、有界Doris集合读取和局部算法；连接及准入额度仍由共享执行作用域持有。 */
public final class LocalGraphAnalysis {
    public static final String CONSISTENCY = "MATERIALIZED_OBSERVATION";
    private LocalGraphAnalysis() {}

    public record Request(String graph, Schema schema, LocalGraphProcedures.Options options,
                          List<ElementLookup.Target> targets) {
        public Request { targets = List.copyOf(targets); }
    }

    private record Node(String identity, Object key, GraphValue.Vertex vertex) {}

    /** 运行数量在去重前限制；身份格式和映射依赖在借连接前校验。 */
    public static Request prepare(String graph, Schema schema, LocalGraphProcedures.Options options,
                                  AnalysisScope scope) throws SQLException {
        scope.check();
        scope.count("ANALYSIS_PAIRS", scope.limits().maxPairs(), options.pairs().size());
        var endpoints = options.endpoints();
        scope.count("ANALYSIS_VERTICES", scope.limits().maxVertices(), endpoints.size());
        var selected = LocalGraphProcedures.bindings(graph, schema, options);
        var targets = new ArrayList<ElementLookup.Target>();
        for (var endpoint : endpoints) {
            scope.check();
            targets.add(ElementLookup.decode(graph, selected, endpoint.elementId(), endpoint.label()));
        }
        return new Request(graph, selected, options, targets);
    }

    public static List<List<Object>> read(Request request, Map<String, Map<String, String>> columns,
                                         GraphElements.Runner runner, Query.ExecutionLimits executionLimits,
                                         AnalysisScope scope) throws SQLException {
        var work = new Query.ResultBudget(executionLimits);
        var nodes = locate(request, columns, runner, work, scope);
        scope.cancellation().observation().add(Work.SEEDS,
                nodes.stream().map(node -> node.vertex().elementId()).distinct().count());
        if (request.options().kind() == LocalGraphProcedures.Kind.JACCARD)
            return similarity(request, nodes, runner, scope);
        return cycle(request, nodes, runner, work, scope);
    }

    private static List<Node> locate(Request request, Map<String, Map<String, String>> columns,
                                     GraphElements.Runner runner, Query.ResultBudget work,
                                     AnalysisScope scope) throws SQLException {
        var groups = new LinkedHashMap<String, LinkedHashMap<String, Object>>();
        var representatives = new HashMap<String, ElementLookup.Target>();
        var nodes = new ArrayList<Node>();
        String prefix = ElementLookup.scope(request.graph());
        for (var target : request.targets()) {
            scope.check();
            Object key = target.key(request.schema(), columns);
            String rawId = GraphValue.sourceId(key);
            String id = prefix + GraphValue.elementId(false, target.identity(), key);
            var vertex = new GraphValue.Vertex(id, rawId, List.of(target.identity()), Map.of());
            // 身份、队列及索引均按保守多份估算，不能只检查最后一行输出。
            work.addRow(List.of(id, id, rawId, target.label()));
            nodes.add(new Node(target.identity(), key, vertex));
            groups.computeIfAbsent(target.label(), ignored -> new LinkedHashMap<>()).putIfAbsent(rawId, key);
            representatives.putIfAbsent(target.label(), target);
        }
        for (var group : groups.entrySet()) {
            scope.check();
            var expected = group.getValue();
            var seen = new HashSet<String>();
            var rows = runner.run(LocalGraphSql.vertices(request.schema(), representatives.get(group.getKey()),
                    new ArrayList<>(expected.values())));
            for (var row : rows) {
                scope.check();
                String id = GraphValue.sourceId(row.getFirst());
                if (!expected.containsKey(id) || !seen.add(id)) throw new SQLException("分析端点原生身份不一致");
            }
            if (seen.size() != expected.size()) throw new ElementLookup.NotFound();
        }
        return List.copyOf(nodes);
    }

    private static List<List<Object>> similarity(Request request, List<Node> nodes, GraphElements.Runner runner,
                                                 AnalysisScope scope) throws SQLException {
        var domains = new TreeSet<String>();
        for (var edge : request.schema().edges().values()) {
            domains.add(request.schema().identityLabel(edge.from()));
            domains.add(request.schema().identityLabel(edge.to()));
        }
        var result = new ArrayList<List<Object>>();
        for (int pair = 0; pair < nodes.size(); pair += 2) {
            scope.cancellation().observation().add(Work.CANDIDATES, 1);
            var left = nodes.get(pair);
            var right = nodes.get(pair + 1);
            long leftCount = 0, rightCount = 0, common = 0;
            for (String domain : domains) {
                scope.check();
                var rows = runner.run(LocalGraphSql.similarity(request.schema(), left.identity(), left.key(),
                        right.identity(), right.key(), domain, request.options().direction(), scope.limits().maxNeighbors()));
                if (rows.size() != 1 || rows.getFirst().size() != 3) throw new SQLException("相似度计数结果形状错误");
                var row = rows.getFirst();
                long a = count(row.get(0)), b = count(row.get(1)), c = count(row.get(2));
                if (c > a || c > b) throw new SQLException("相似度交集计数不一致");
                scope.cancellation().observation().add(Work.NEIGHBORS, a + b);
                leftCount += a;
                rightCount += b;
                common += c;
                scope.count("ANALYSIS_NEIGHBORS", scope.limits().maxNeighbors(), leftCount);
                scope.count("ANALYSIS_NEIGHBORS", scope.limits().maxNeighbors(), rightCount);
            }
            long union = leftCount + rightCount - common;
            result.add(Collections.unmodifiableList(Arrays.asList(left.vertex().elementId(), right.vertex().elementId(),
                    leftCount, rightCount, common, union, union == 0 ? null : (double) common / union, CONSISTENCY)));
        }
        scope.check();
        return List.copyOf(result);
    }

    private static long count(Object value) throws SQLException {
        try {
            if (!(value instanceof Number)) throw new ArithmeticException();
            long count = new java.math.BigDecimal(value.toString()).longValueExact();
            if (count < 0) throw new ArithmeticException();
            return count;
        } catch (ArithmeticException error) { throw new SQLException("相似度计数不是非负整数", error); }
    }

    private static List<List<Object>> cycle(Request request, List<Node> nodes, GraphElements.Runner runner,
                                            Query.ResultBudget work, AnalysisScope scope) throws SQLException {
        var vertices = new TreeMap<String, GraphValue.Vertex>();
        var groups = new TreeMap<String, LinkedHashMap<String, Object>>();
        for (var node : nodes) {
            scope.check();
            vertices.putIfAbsent(node.vertex().elementId(), node.vertex());
            groups.computeIfAbsent(node.identity(), ignored -> new LinkedHashMap<>())
                    .putIfAbsent(GraphValue.sourceId(node.key()), node.key());
        }
        var edges = new TreeMap<String, GraphValue.Edge>();
        String prefix = ElementLookup.scope(request.graph());
        for (var entry : request.schema().edges().entrySet()) {
            scope.check();
            var mapping = entry.getValue();
            String from = request.schema().identityLabel(mapping.from());
            String to = request.schema().identityLabel(mapping.to());
            if (!groups.containsKey(from) || !groups.containsKey(to)) continue;
            var rows = runner.run(LocalGraphSql.edges(request.schema(), entry.getKey(),
                    new ArrayList<>(groups.get(from).values()), new ArrayList<>(groups.get(to).values()),
                    scope.limits().maxEdges() - edges.size()));
            for (var row : rows) {
                scope.check();
                String id = prefix + GraphValue.elementId(true, entry.getKey(), row.get(0));
                var edge = new GraphValue.Edge(id, GraphValue.sourceId(row.get(0)), entry.getKey(),
                        prefix + GraphValue.elementId(false, from, row.get(1)),
                        prefix + GraphValue.elementId(false, to, row.get(2)), Map.of());
                var previous = edges.get(id);
                if (previous != null && !previous.equals(edge)) throw new SQLException("同一边身份对应冲突端点，请修复源数据");
                if (previous == null) {
                    scope.cancellation().observation().add(Work.NEIGHBORS, 1);
                    scope.count("ANALYSIS_EDGES", scope.limits().maxEdges(), edges.size() + 1L);
                    work.addRow(List.of(id, id, edge.source(), edge.target(), edge.source(), edge.target()));
                    edges.put(id, edge);
                }
            }
        }
        String mappingIdentity = mappingIdentity(request);
        var analysis = DependencyAnalysis.analyze(vertices, edges.values(), mappingIdentity, scope);
        return List.of(Collections.unmodifiableList(Arrays.asList(analysis.hasCycle(), analysis.cycle(),
                analysis.topologicalOrder(), analysis.digest(), CONSISTENCY)));
    }

    /** 摘要v1的映射编码显式定义字段与列表长度，不依赖Java record.toString的排版。 */
    private static String mappingIdentity(Request request) {
        var fields = new ArrayList<String>();
        fields.add(Long.toString(request.options().mappingVersion()));
        fields.add(Integer.toString(request.schema().vertices().size()));
        for (var item : request.schema().vertices().entrySet()) {
            fields.add(item.getKey());
            fields.add(item.getValue().source().key());
            fields.add(request.schema().identityLabel(item.getKey()));
            keyFields(fields, item.getValue().ids());
        }
        fields.add(Integer.toString(request.schema().edges().size()));
        for (var item : request.schema().edges().entrySet()) {
            fields.add(item.getKey());
            var edge = item.getValue();
            fields.add(edge.source().key());
            fields.add(edge.from());
            fields.add(edge.to());
            keyFields(fields, edge.ids());
            keyFields(fields, edge.sources());
            keyFields(fields, edge.targets());
        }
        var encoded = new StringBuilder();
        for (String field : fields) {
            int length = field.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            encoded.append(length).append(':').append(field);
        }
        return encoded.toString();
    }

    private static void keyFields(List<String> fields, List<String> keys) {
        fields.add(Integer.toString(keys.size()));
        fields.addAll(keys);
    }

}
