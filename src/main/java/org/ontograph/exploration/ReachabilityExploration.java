package org.ontograph.exploration;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.MultiSourceReachability;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphValue;
import org.ontograph.planner.Compiler;
import org.ontograph.planner.ReachabilityProcedure;

import static org.ontograph.metadata.Schema.ident;

/** 多源身份准备与批量存在性检查；每个请求仅使用已取得的同一份映射。 */
public final class ReachabilityExploration {
    private ReachabilityExploration() {
    }

    public record Request(String scope, Schema schema, List<ElementLookup.Target> sources, VariablePath.Segment segment) {
        public Request {
            sources = List.copyOf(sources);
        }
    }

    public static Request prepare(String graph, Schema schema, ReachabilityProcedure.Options options) {
        Schema.validate(schema);
        var sources = options.sources().stream()
                .map(source -> ElementLookup.decode(graph, schema, source.elementId(), source.label())).toList();
        var types = new LinkedHashSet<>(options.relationshipTypes().isEmpty() ? schema.edges().keySet() : options.relationshipTypes());
        if (types.size() > ReachabilityProcedure.MAX_RELATIONSHIP_TYPES || !schema.edges().keySet().containsAll(types))
            throw new IllegalArgumentException("影响范围关系类型不存在或超过32种，请缩小筛选");
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        for (var source : sources) vertices.putAll(source.selected(schema).vertices());
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        for (String type : types) {
            var edge = schema.edges().get(type);
            edges.put(type, edge);
            for (String label : List.of(edge.from(), edge.to())) {
                vertices.put(label, schema.vertices().get(label));
                String identity = schema.identityLabel(label);
                vertices.put(identity, schema.vertices().get(identity));
            }
        }
        var identities = new LinkedHashMap<String, String>();
        for (String label : vertices.keySet())
            if (!schema.identityLabel(label).equals(label)) identities.put(label, schema.identityLabel(label));
        var selected = new Schema(vertices, edges, identities);
        var relations = types.stream().map(type -> new VariablePath.Relation(type, List.of(), true)).toList();
        var segment = new VariablePath.Segment(null, null, relations, options.direction().name(), 0, options.maxHops(), true);
        return new Request(ElementLookup.scope(graph), selected, sources, segment);
    }

    public static List<List<Object>> read(Request request, Map<String, Map<String, String>> columns,
                                         GraphElements.Runner runner, QueryCancellation cancellation,
                                         ReachabilityLimits limits, int maxRows, Query.ExecutionLimits executionLimits,
                                         long deadline) throws SQLException {
        // 按所选标签分别校验；主/子标签请求不能在成员资格校验前合并。
        var groups = new LinkedHashMap<String, List<ElementLookup.Target>>();
        for (var source : request.sources) groups.computeIfAbsent(source.label(), ignored -> new ArrayList<>()).add(source);
        var unique = new LinkedHashMap<MultiSourceReachability.Key, MultiSourceReachability.Node>();
        var inputBudget = new Query.ResultBudget(executionLimits);
        for (var group : groups.values()) {
            var target = group.getFirst();
            var requested = new LinkedHashMap<String, Object>();
            for (var source : group) {
                Object key = source.key(request.schema, columns);
                inputBudget.addRow(List.of(source.identity(), source.label(), GraphValue.sourceId(key)));
                requested.putIfAbsent(GraphValue.sourceId(key), key);
            }
            var keys = new ArrayList<>(requested.values());
            for (int offset = 0; offset < keys.size(); offset += limits.batchSize()) {
                MultiSourceReachability.check(cancellation, deadline, limits);
                var batch = keys.subList(offset, Math.min(offset + limits.batchSize(), keys.size()));
                var expected = new HashSet<String>();
                batch.forEach(key -> expected.add(GraphValue.sourceId(key)));
                var seen = new HashSet<String>();
                var bufferBudget = new Query.ResultBudget(executionLimits);
                for (var row : runner.run(seeds(request.schema, target, batch))) {
                    MultiSourceReachability.check(cancellation, deadline, limits);
                    Object key = row.getFirst();
                    String value = GraphValue.sourceId(key);
                    bufferBudget.addRow(List.of(value));
                    if (!expected.contains(value) || !seen.add(value))
                        throw new SQLException("影响范围起点原生身份键不唯一或与请求不一致，请检查源数据");
                    var node = new MultiSourceReachability.Node(target.identity(), key);
                    unique.putIfAbsent(node.key(), node);
                }
                if (seen.size() != expected.size()) throw new ElementLookup.NotFound();
            }
        }
        return MultiSourceReachability.read(request.schema, request.scope, List.copyOf(unique.values()), request.segment,
                limits, maxRows, executionLimits, deadline, runner, cancellation, columns);
    }

    private static Compiler.Plan seeds(Schema schema, ElementLookup.Target target, List<Object> keys) throws SQLException {
        var mapping = schema.vertices().get(target.label());
        var ids = KeySql.columns("v", mapping.ids());
        String join = "";
        if (!target.identity().equals(target.label())) {
            var primary = schema.vertices().get(target.identity());
            join = " JOIN " + ident(primary.table()) + " p ON " + KeySql.equal(ids, KeySql.columns("p", primary.ids()));
        }
        var parameters = new ArrayList<Object>();
        // 全批最多读取2*N行；遇到第二个相同键立即失败，避免重复源数据无限加载。
        // 有缺失时仍整条失败，不将缺失解释为孤立点。
        return new Compiler.Plan("SELECT " + String.join(",", ids) + " FROM " + ident(mapping.table()) + " v" + join
                + " WHERE " + KeySql.in(ids, keys, parameters) + " LIMIT " + (keys.size() * 2), List.copyOf(parameters),
                new ResultShape(List.of(new ResultShape.Key(ids.size()))));
    }
}
