package org.ontograph.planner;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

import org.ontograph.parser.CypherParser;

/**
 * 共享只读参数解析能力，不持有SQL绑定位置；普通查询、种子和最短路径分别维护自己的参数顺序。
 */
final class QueryParameters {
    /**
     * 输入条件展开后的绑定值预算，不是请求Map的条目数，也不是Doris的参数数量限制。
     * 同一参数多次引用或IN展开会分别占用位置；普通谓词、列表量词及路径计划在各自编译阶段计数。
     * 调整时须核对这些调用方及Frontier最终回填预算，避免只改一处产生不一致的允许范围。
     */
    static final int MAX_PARAMETERS = 4096;
    /** 参数键不带美元符号，使用与当前PARAM语法一致的ASCII标识符；匹配区分大小写。 */
    private static final Pattern PARAMETER_NAME = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");

    private final Map<String, Object> arguments;
    private final int maxListValues;

    private QueryParameters(Map<String, Object> arguments, int maxListValues) {
        this.arguments = arguments;
        this.maxListValues = maxListValues;
    }

    // 在语法解析前校验并快照；执行只能读取实际通过校验的值，不能保留调用方的可变集合。
    static QueryParameters validate(Map<String, Object> arguments) {
        return validate(arguments, Compiler.DEFAULT_MAX_LIST_VALUES);
    }

    static QueryParameters validate(Map<String, Object> arguments, int maxListValues) {
        validateListLimit(maxListValues);
        if (arguments == null) arguments = Map.of();
        var snapshot = new LinkedHashMap<String, Object>();
        arguments.forEach((name, value) -> {
            if (name == null || !PARAMETER_NAME.matcher(name).matches())
                throw new IllegalArgumentException("parameters 的键必须是省略美元符号的合法参数名");
            if (value instanceof List<?> list) {
                // 先拒绝明显超限的输入，避免为它分配副本；复制后再次核对实际接受的长度。
                if (list.size() > maxListValues)
                    throw new IllegalArgumentException("IN 列表最多允许 " + maxListValues + " 个值");
                var values = new ArrayList<>(list);
                if (values.size() > maxListValues)
                    throw new IllegalArgumentException("IN 列表最多允许 " + maxListValues + " 个值");
                values.forEach(item -> scalar(item, "parameters." + name));
                snapshot.put(name, List.copyOf(values));
            } else {
                scalar(value, "parameters." + name);
                snapshot.put(name, value);
            }
        });
        return new QueryParameters(Collections.unmodifiableMap(snapshot), maxListValues);
    }

    /** 单个列表不能超过现有总绑定值预算；重复引用仍会另行累计，不能绕过总上限。 */
    static void validateListLimit(int maximum) {
        if (maximum < 1 || maximum > MAX_PARAMETERS) {
            throw new IllegalArgumentException("graph.query.max-list-values 必须在1到" + MAX_PARAMETERS + "之间");
        }
    }

    /** 参数列表及内联列表均使用本次编译的同一上限。 */
    int maxListValues() {
        return maxListValues;
    }

    /** 先区分缺参，再由调用位置校验标量或列表类型；只返回参数名，不在错误中回显参数值。 */
    Object get(String name) {
        if (!arguments.containsKey(name)) {
            throw new IllegalArgumentException("缺少参数 $" + name);
        }
        return arguments.get(name);
    }

    Object literal(CypherParser.LiteralContext value) {
        String text = value.getText();
        if (value.PARAM() != null) {
            Object argument = get(text.substring(1));
            scalar(argument, "参数 " + text);
            return argument;
        }
        if (value.NUMBER() != null) return new BigDecimal(text);
        return text.substring(1, text.length() - 1);
    }

    private static void scalar(Object value, String name) {
        if (!(value instanceof String || value instanceof Number))
            throw new IllegalArgumentException(name + " 必须是数值或字符串，不能为 null 或嵌套列表");
        if (value instanceof Double doubleValue && !Double.isFinite(doubleValue)
                || value instanceof Float floatValue && !Float.isFinite(floatValue))
            throw new IllegalArgumentException(name + " 必须是有限数值");
    }

}
