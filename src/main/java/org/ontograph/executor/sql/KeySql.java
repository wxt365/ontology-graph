package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;

import static org.ontograph.metadata.Schema.ident;

/**
 * 集中生成按分量比较、绑定和投影的 Doris 键表达式，单键 SQL 保持兼容。
 */
public final class KeySql {
    private KeySql() {
    }

    public static List<String> columns(String alias, List<String> columns) {
        String prefix = alias == null || alias.isEmpty() ? "" : alias + ".";
        return columns.stream().map(column -> prefix + ident(column)).toList();
    }

    public static String field(String base, int part, int width) {
        return width == 1 ? base : base + "_" + part;
    }

    public static String equal(List<String> a, List<String> b) {
        if (a.size() != b.size() || a.isEmpty()) throw new IllegalArgumentException("键分量数不一致");
        var terms = new ArrayList<String>();
        for (int index = 0; index < a.size(); index++) terms.add(a.get(index) + " = " + b.get(index));
        return String.join(" AND ", terms);
    }

    public static String different(List<String> a, List<String> b) {
        return a.size() == 1 ? a.getFirst() + " <> " + b.getFirst() : "NOT (" + equal(a, b) + ")";
    }

    public static String present(List<String> columns) {
        return String.join(" AND ", columns.stream().map(column -> column + " IS NOT NULL").toList());
    }

    public static String missing(List<String> columns) {
        return String.join(" OR ", columns.stream().map(column -> column + " IS NULL").toList());
    }

    public static List<String> projections(List<String> columns, String base) {
        var result = new ArrayList<String>();
        for (int index = 0; index < columns.size(); index++)
            result.add(columns.get(index) + " AS " + field(base, index, columns.size()));
        return result;
    }

    public static String in(List<String> columns, List<Object> values, List<Object> parameters) throws SQLException {
        var rows = new ArrayList<String>();
        if (values.isEmpty()) return "1=0";
        for (Object value : values) {
            parameters.addAll(GraphKey.parts(value, columns.size()));
            rows.add(columns.size() == 1 ? "?" : "(" + equal(columns, Collections.nCopies(columns.size(), "?")) + ")");
        }
        // Doris 当前语法不接受行值 IN，复合批次使用原生等值析取，不退化为拼接字符串比较。
        return columns.size() == 1 ? columns.getFirst() + " IN (" + String.join(",", rows) + ")" : "(" + String.join(" OR ", rows) + ")";
    }

    /**
     * 各原生分量先无损转字符串并携带字节长度，仅供去重/选择排序，联接仍使用原列。
     */
    public static String encode(List<String> columns) {
        if (columns.size() == 1) return "CAST(" + columns.getFirst() + " AS STRING)";
        var values = new ArrayList<String>();
        for (String column : columns) {
            String value = "CAST(" + column + " AS STRING)";
            values.add("LENGTH(" + value + ")");
            values.add("':'");
            values.add(value);
        }
        return "CONCAT(" + String.join(",", values) + ")";
    }
}
