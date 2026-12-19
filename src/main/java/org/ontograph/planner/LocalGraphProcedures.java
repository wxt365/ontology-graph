package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.sql.Query;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;

/** 3C固定过程的结构与映射依赖合同，不开放任意对象或SQL。 */
public final class LocalGraphProcedures {
    /** 持久文档的结构硬界限；实际运行额度由graph.local-analysis进一步收紧。 */
    public static final int MAX_PAIRS = 512;
    public static final int MAX_VERTICES = 1024;
    public static final int MAX_RELATIONSHIP_TYPES = 32;
    public enum Kind {JACCARD, CYCLE}
    public record Endpoint(String elementId, String label) {}
    public record Pair(Endpoint left, Endpoint right) {}
    public record Options(Kind kind, long mappingVersion, List<Pair> pairs, List<Endpoint> vertices,
                          List<String> relationshipTypes, String direction) {
        public Options {
            pairs = List.copyOf(pairs);
            vertices = List.copyOf(vertices);
            relationshipTypes = List.copyOf(relationshipTypes);
        }
        public List<Endpoint> endpoints() {
            if (kind == Kind.CYCLE) return vertices;
            var result = new ArrayList<Endpoint>();
            for (var pair : pairs) { result.add(pair.left()); result.add(pair.right()); }
            return List.copyOf(result);
        }
    }
    public static final List<String> JACCARD_COLUMNS = List.of("leftElementId", "rightElementId", "leftNeighbors",
            "rightNeighbors", "commonNeighbors", "unionNeighbors", "jaccard", "inputConsistency");
    public static final List<String> CYCLE_COLUMNS = List.of("hasCycle", "cycle", "topologicalOrder", "inputDigest", "inputConsistency");
    private LocalGraphProcedures() {}

    public static Kind kind(CypherParser.ProcedureQueryContext call) {
        if (call == null || !"algo".equalsIgnoreCase(call.namespace.getText())) return null;
        if ("jaccard".equalsIgnoreCase(call.procedure.getText())) return Kind.JACCARD;
        if ("cycleDetection".equalsIgnoreCase(call.procedure.getText())) return Kind.CYCLE;
        return null;
    }

    public static Options parse(CypherParser.ProcedureQueryContext call, Map<String, Object> parameters,
                                Query.ExecutionLimits limits) {
        Kind kind = kind(call);
        if (kind == null) throw new IllegalArgumentException("不支持的3C过程");
        String name = call.argument.getText().substring(1);
        if (parameters.size() != 1 || !parameters.containsKey(name))
            throw new IllegalArgumentException("过程必须且只能提供一个同名options参数");
        return options(kind, parameters.get(name), limits);
    }

    /** 文档只使用结构硬界限；运行时再应用可调的更小额度。 */
    public static Options options(Kind kind, Object input, Query.ExecutionLimits limits) {
        var fields = kind == Kind.JACCARD ? Set.of("mappingVersion", "pairs", "relationshipTypes", "direction")
                : Set.of("mappingVersion", "vertices", "relationshipTypes");
        var value = object(input, fields);
        long version = version(value.get("mappingVersion"));
        var budget = new Query.ResultBudget(limits);
        var types = new ArrayList<String>();
        for (Object item : list(value.get("relationshipTypes"), MAX_RELATIONSHIP_TYPES)) {
            String type = text(item); Schema.ident(type);
            if (types.contains(type)) throw new IllegalArgumentException("关系类型不能重复");
            types.add(type); budget.addRow(List.of(type));
        }
        var pairs = new ArrayList<Pair>();
        var vertices = new ArrayList<Endpoint>();
        String direction = "OUT";
        if (kind == Kind.JACCARD) {
            direction = text(value.get("direction"));
            if (!Set.of("OUT", "IN", "BOTH").contains(direction)) throw new IllegalArgumentException("无效方向");
            for (Object item : list(value.get("pairs"), MAX_PAIRS)) {
                var pair = object(item, Set.of("left", "right"));
                var left = endpoint(pair.get("left"), budget);
                var right = endpoint(pair.get("right"), budget);
                pairs.add(new Pair(left, right));
            }
        } else {
            for (Object item : list(value.get("vertices"), MAX_VERTICES)) vertices.add(endpoint(item, budget));
        }
        return new Options(kind, version, pairs, vertices, types, direction);
    }

    public static Schema bindings(String graph, Schema schema, Options options) {
        var vertices = new TreeMap<String, Schema.Mapping>();
        var edges = new TreeMap<String, Schema.Mapping>();
        for (var endpoint : options.endpoints()) {
            var target = ElementLookup.decode(graph, schema, endpoint.elementId(), endpoint.label());
            target.selected(schema).vertices().forEach((label, mapping) -> vertices.put(label, keys(mapping)));
        }
        for (String type : options.relationshipTypes()) {
            var edge = schema.edges().get(type);
            if (edge == null) throw new IllegalArgumentException("关系类型不存在：" + type);
            edges.put(type, keys(edge));
            for (String label : List.of(edge.from(), edge.to())) {
                vertices.put(label, keys(schema.vertices().get(label)));
                String primary = schema.identityLabel(label);
                vertices.put(primary, keys(schema.vertices().get(primary)));
            }
        }
        var identities = new TreeMap<String, String>();
        for (String label : vertices.keySet()) if (!schema.identityLabel(label).equals(label))
            identities.put(label, schema.identityLabel(label));
        return new Schema(vertices, edges, identities);
    }

    private static Schema.Mapping keys(Schema.Mapping value) { return value.withProperties(Map.of()); }
    private static Endpoint endpoint(Object input, Query.ResultBudget budget) {
        var value = object(input, Set.of("elementId", "label"));
        String id = text(value.get("elementId"));
        String label = value.containsKey("label") ? text(value.get("label")) : null;
        budget.addRow(label == null ? List.of(id) : List.of(id, label));
        return new Endpoint(id, label);
    }
    private static Map<?, ?> object(Object value, Set<String> fields) {
        if (!(value instanceof Map<?, ?> map) || map.size() > fields.size()) throw new IllegalArgumentException("算法参数必须为规定字段的对象");
        for (var item : map.entrySet()) if (!(item.getKey() instanceof String key) || !fields.contains(key) || item.getValue() == null)
            throw new IllegalArgumentException("算法参数含未知字段或null");
        return map;
    }
    private static List<?> list(Object value, int max) {
        if (!(value instanceof List<?> items) || items.isEmpty() || items.size() > max)
            throw new IllegalArgumentException("算法数组不能为空且最多" + max + "项");
        return items;
    }
    private static String text(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("算法文本不能为空");
        return text;
    }
    private static long version(Object value) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof BigInteger))
            throw new IllegalArgumentException("mappingVersion须为正整数");
        var n = new BigInteger(value.toString());
        if (n.signum() < 1 || n.bitLength() > 63) throw new IllegalArgumentException("mappingVersion超出范围");
        return n.longValueExact();
    }
}
