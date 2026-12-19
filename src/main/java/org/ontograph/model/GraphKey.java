package org.ontograph.model;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;

/**
 * 复合键在执行期间保留原生分量；字符串只用于身份编码，不用于替代 Doris 原生键比较。
 */
public final class GraphKey {
    private GraphKey() {
    }

    public record Tuple(List<Object> values) {
        public Tuple {
            if (values.size() < 2 || values.size() > 8) throw new IllegalArgumentException("复合键分量数必须为 2～8");
            values = List.copyOf(values);
            for (Object value : values)
                if (!(value instanceof String || value instanceof Byte || value instanceof Short
                        || value instanceof Integer || value instanceof Long || value instanceof BigInteger || value instanceof BigDecimal))
                    throw new IllegalArgumentException("复合键分量只支持字符串或精确数值");
        }

        public String identity() {
            var result = new StringBuilder("k1;").append(values.size()).append(';');
            for (Object value : values) {
                String text = value instanceof BigDecimal number ? number.stripTrailingZeros().toPlainString() : value.toString();
                // Connector/J 可能将 Doris LARGEINT 返回为 String，身份不能依赖 JDBC 的包装类。
                // 同一身份域的逐位置 SQL 类型在发布时固定，因此保留文本和分量边界即可。
                result.append(text.getBytes(StandardCharsets.UTF_8).length).append(':').append(text);
            }
            return result.toString();
        }
    }

    public static Object read(List<Object> row, int offset, int width, boolean nullable) throws SQLException {
        // 单键是邻接与图元素的常见路径，避免每行创建切片和两条 Stream。
        if (width == 1) {
            Object value = row.get(offset);
            if (value == null) {
                if (nullable) return null;
                throw new SQLException("Doris 返回了不完整的图身份键");
            }
            if (!(value instanceof Number || value instanceof String))
                throw new SQLException("图身份键只支持数值或字符串");
            return value;
        }
        var values = row.subList(offset, offset + width);
        if (nullable && values.stream().allMatch(Objects::isNull)) return null;
        if (values.stream().anyMatch(Objects::isNull)) throw new SQLException("Doris 返回了不完整的图身份键");
        try {
            return new Tuple(values);
        } catch (IllegalArgumentException error) {
            throw new SQLException("Doris 返回了不支持的图身份键", error);
        }
    }

    public static List<Object> parts(Object value, int width) throws SQLException {
        if (width == 1 && !(value instanceof Tuple) && (value instanceof String || value instanceof Number))
            return List.of(value);
        if (value instanceof Tuple tuple && tuple.values.size() == width) return tuple.values;
        throw new SQLException("原生键分量数与映射不一致");
    }
}
