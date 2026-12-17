package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.parser.CypherParser;

/** 固定只读过程的参数合同；不放宽普通MATCH的标量/列表参数规则。 */
public final class ReachabilityProcedure {
    private static final Set<String> FIELDS = Set.of("mappingVersion", "sources", "direction", "relationshipTypes", "maxHops");
    private static final Set<String> SOURCE_FIELDS = Set.of("elementId", "label");
    public static final int MAX_RELATIONSHIP_TYPES = 32;
    public static final List<String> COLUMNS = List.of("elementId", "distance", "sourceElementId");

    private ReachabilityProcedure() {
    }

    public enum Direction {OUT, IN, BOTH}

    public record Source(String elementId, String label) {
    }

    public record Options(long mappingVersion, List<Source> sources, Direction direction,
                          List<String> relationshipTypes, int maxHops) {
        public Options {
            sources = List.copyOf(sources);
            relationshipTypes = List.copyOf(relationshipTypes);
        }
    }

    public static Options parse(CypherParser.ProcedureQueryContext call, Map<String, Object> parameters,
                                ReachabilityLimits limits, int maxListValues, Query.ExecutionLimits executionLimits) {
        if (!"algo".equalsIgnoreCase(call.namespace.getText())
                || !"reachability".equalsIgnoreCase(call.procedure.getText()))
            throw new IllegalArgumentException("仅支持独立调用CALL algo.reachability($options)");
        String name = call.argument.getText().substring(1);
        if (parameters.size() != 1 || !parameters.containsKey(name))
            throw new IllegalArgumentException("过程必须且只能提供一个与语句同名的options参数");
        return options(parameters.get(name), limits, maxListValues, executionLimits);
    }

    /** 资产默认值与卡片正文复用固定结构校验；调用方分别传入存储或当前运行预算。 */
    public static Options options(Object input, ReachabilityLimits limits, int maxListValues,
                                  Query.ExecutionLimits executionLimits) {
        var options = object(input, FIELDS, "options");
        long version = integer(options.get("mappingVersion"), 1, Long.MAX_VALUE, "mappingVersion");
        int hops = (int) integer(options.get("maxHops"), 0, Integer.MAX_VALUE, "maxHops");
        Direction direction;
        try {
            if (!(options.get("direction") instanceof String text)) throw new IllegalArgumentException();
            direction = Direction.valueOf(text);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("direction必须为OUT、IN或BOTH");
        }
        if (!(options.get("sources") instanceof List<?> values) || values.isEmpty()
                || values.size() > Math.min(limits.maxSources(), maxListValues))
            throw new IllegalArgumentException("sources必须为非空数组，去重前最多" + Math.min(limits.maxSources(), maxListValues) + "项");
        var budget = new Query.ResultBudget(executionLimits);
        var sources = new ArrayList<Source>();
        for (Object value : values) {
            var source = object(value, SOURCE_FIELDS, "source");
            String id = text(source.get("elementId"), "elementId");
            String label = source.containsKey("label") ? text(source.get("label"), "label") : null;
            budget.addRow(label == null ? List.of(id) : List.of(id, label));
            sources.add(new Source(id, label));
        }
        var types = new ArrayList<String>();
        if (options.containsKey("relationshipTypes")) {
            if (!(options.get("relationshipTypes") instanceof List<?> list)
                    || list.size() > Math.min(MAX_RELATIONSHIP_TYPES, maxListValues))
                throw new IllegalArgumentException("relationshipTypes必须为有界数组，最多" + Math.min(MAX_RELATIONSHIP_TYPES, maxListValues) + "项");
            var unique = new HashSet<String>();
            for (Object value : list) {
                String type = text(value, "relationshipTypes");
                if (!unique.add(type)) throw new IllegalArgumentException("关系类型不能重复");
                budget.addRow(List.of(type));
                types.add(type);
            }
        }
        return new Options(version, sources, direction, types, hops);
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

    private static long integer(Object value, long min, long max, String name) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger))
            throw new IllegalArgumentException(name + "必须是范围内的整数");
        var number = new BigInteger(value.toString());
        if (number.compareTo(BigInteger.valueOf(min)) < 0 || number.compareTo(BigInteger.valueOf(max)) > 0)
            throw new IllegalArgumentException(name + "必须在" + min + ".." + max + "之间");
        return number.longValue();
    }
}
