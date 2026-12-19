package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.sql.Query;
import org.ontograph.parser.CypherParser;

/** 3B加权最短路径的固定过程参数合同。 */
public final class WeightedShortestPathProcedure {
    private static final Set<String> FIELDS = Set.of("mappingVersion", "source", "target", "relationshipType",
            "direction", "weightProperty");
    private static final Set<String> ENDPOINT_FIELDS = Set.of("elementId", "label");
    public static final List<String> COLUMNS = List.of("path", "totalCost", "found", "inputDigest", "inputConsistency");

    private WeightedShortestPathProcedure() {
    }

    public enum Direction {OUT, IN, BOTH}

    public record Endpoint(String elementId, String label) {
    }

    public record Options(long mappingVersion, Endpoint source, Endpoint target, String relationshipType,
                          Direction direction, String weightProperty) {
    }

    public static boolean matches(CypherParser.ProcedureQueryContext call) {
        return "algo".equalsIgnoreCase(call.namespace.getText())
                && "weightedShortestPath".equalsIgnoreCase(call.procedure.getText());
    }

    public static Options parse(CypherParser.ProcedureQueryContext call, Map<String, Object> parameters,
                                int maxListValues, Query.ExecutionLimits limits) {
        if (!matches(call)) throw new IllegalArgumentException("仅支持独立调用CALL algo.weightedShortestPath($options)");
        String name = call.argument.getText().substring(1);
        if (parameters.size() != 1 || !parameters.containsKey(name))
            throw new IllegalArgumentException("过程必须且只能提供一个与语句同名的options参数");
        return options(parameters.get(name), limits);
    }

    public static Options options(Object input, Query.ExecutionLimits limits) {
        var value = object(input, FIELDS, "options");
        long version = integer(value.get("mappingVersion"), "mappingVersion");
        var source = endpoint(value.get("source"), "source");
        var target = endpoint(value.get("target"), "target");
        String relation = text(value.get("relationshipType"), "relationshipType");
        String weight = text(value.get("weightProperty"), "weightProperty");
        Direction direction;
        try {
            direction = Direction.valueOf(text(value.get("direction"), "direction"));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("direction必须为OUT、IN或BOTH");
        }
        var budget = new Query.ResultBudget(limits);
        budget.addRow(List.of(source.elementId(), target.elementId(), relation, direction.name(), weight));
        return new Options(version, source, target, relation, direction, weight);
    }

    private static Endpoint endpoint(Object value, String name) {
        var object = object(value, ENDPOINT_FIELDS, name);
        return new Endpoint(text(object.get("elementId"), name + ".elementId"),
                object.containsKey("label") ? text(object.get("label"), name + ".label") : null);
    }

    private static Map<?, ?> object(Object value, Set<String> fields, String name) {
        if (!(value instanceof Map<?, ?> map) || map.size() > fields.size())
            throw new IllegalArgumentException(name + "必须是规定字段的对象");
        for (var entry : map.entrySet())
            if (!(entry.getKey() instanceof String key) || !fields.contains(key) || entry.getValue() == null)
                throw new IllegalArgumentException(name + "含未知字段或null");
        return map;
    }

    private static String text(Object value, String name) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException(name + "必须为非空字符串");
        return text;
    }

    private static long integer(Object value, String name) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger))
            throw new IllegalArgumentException(name + "必须是正整数");
        var number = new BigInteger(value.toString());
        if (number.signum() <= 0 || number.bitLength() > 63)
            throw new IllegalArgumentException(name + "必须是正整数");
        return number.longValue();
    }
}
