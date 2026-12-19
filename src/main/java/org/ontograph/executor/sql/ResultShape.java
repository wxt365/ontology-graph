package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.metadata.Schema;
import org.ontograph.model.GraphKey;
import org.ontograph.model.GraphValue;

/**
 * 将 Doris 的扁平列投影组装为属性值、顶点、边或固定路径，不再访问数据库。
 */
public record ResultShape(List<Column> columns) {
    public ResultShape {
        columns = List.copyOf(columns);
    }

    public sealed interface Column permits Scalar, Key, DiagnosticKey, Element, Path {
        int width();

        Object read(List<Object> row, int offset) throws SQLException;
    }

    /**
     * 内部计划使用原生键元组；类型分列 UNION 中未选中的键域允许全空。
     */
    public record Key(int width) implements Column {
        public Object read(List<Object> row, int offset) throws SQLException {
            return GraphKey.read(row, offset, width, true);
        }
    }

    /**
     * 诊断保留不完整键的各分量，不能将实际 NULL 与字符串 null 混淆。
     */
    public record DiagnosticKey(int width) implements Column {
        public Object read(List<Object> row, int offset) {
            return width == 1 ? row.get(offset) : Collections.unmodifiableList(new ArrayList<>(row.subList(offset, offset + width)));
        }
    }

    public record Scalar() implements Column {
        public int width() {
            return 1;
        }

        public Object read(List<Object> row, int offset) {
            return row.get(offset);
        }
    }

    public record ElementType(String label, Schema.Mapping mapping) {
        int width(boolean edge) {
            return mapping.ids().size() + (edge ? mapping.sources().size() + mapping.targets().size() : 0) + mapping.properties().size();
        }
    }

    public record Element(Schema schema, boolean edge, List<ElementType> types) implements Column {
        public int width() {
            int width = 1;
            for (var type : types) width += type.width(edge);
            return width;
        }

        private static Map<String, Object> properties(Schema.Mapping mapping, List<Object> row, int offset) {
            // Cypher 图元素的空属性视为不存在，独立属性投影仍保留 null。
            var names = mapping.properties().keySet();
            if (names.isEmpty()) return Map.of();
            if (names.size() == 1) {
                Object value = row.get(offset);
                return value == null ? Map.of() : Map.of(names.iterator().next(), value);
            }
            var properties = new LinkedHashMap<String, Object>();
            for (String name : names) {
                Object value = row.get(offset++);
                if (value != null) properties.put(name, value);
            }
            return properties;
        }

        public Object read(List<Object> row, int offset) throws SQLException {
            String label = (String) row.get(offset++);
            for (var type : types) {
                if (!type.label.equals(label)) {
                    offset += type.width(edge);
                    continue;
                }
                // 复用映射标签常量，不为每一行保留驱动新建的同名字符串。
                label = type.label();
                Object id = GraphKey.read(row, offset, type.mapping.ids().size(), false);
                offset += type.mapping.ids().size();
                String source = null, target = null;
                if (edge) {
                    source = GraphValue.elementId(false, schema.identityLabel(type.mapping.from()), GraphKey.read(row, offset, type.mapping.sources().size(), false));
                    offset += type.mapping.sources().size();
                    target = GraphValue.elementId(false, schema.identityLabel(type.mapping.to()), GraphKey.read(row, offset, type.mapping.targets().size(), false));
                    offset += type.mapping.targets().size();
                }
                var properties = properties(type.mapping, row, offset);
                if (edge) return new GraphValue.Edge(GraphValue.elementId(true, label, id), GraphValue.sourceId(id),
                        label, source, target, properties);
                String identity = schema.identityLabel(label);
                return new GraphValue.Vertex(GraphValue.elementId(false, identity, id), GraphValue.sourceId(id),
                        label.equals(identity) ? List.of(label) : List.of(label, identity), properties);
            }
            throw new IllegalStateException("Doris 返回了未知的图标签");
        }
    }

    public record Path(List<Element> elements) implements Column {
        public int width() {
            return elements.stream().mapToInt(Element::width).sum();
        }

        public Object read(List<Object> row, int offset) throws SQLException {
            var vertices = new ArrayList<GraphValue.Vertex>();
            var edges = new ArrayList<GraphValue.Edge>();
            for (var element : elements) {
                Object value = element.read(row, offset);
                offset += element.width();
                if (value instanceof GraphValue.Vertex vertex) vertices.add(vertex);
                else edges.add((GraphValue.Edge) value);
            }
            return new GraphValue.Path(vertices, edges);
        }
    }

    public List<Object> read(List<Object> row) throws SQLException {
        if (columns.isEmpty()) return row;
        var result = new ArrayList<Object>(columns.size());
        int offset = 0;
        for (var column : columns) {
            int width = column.width();
            if (offset + width > row.size()) throw new IllegalStateException("Doris 返回列数与查询投影不一致");
            result.add(column.read(row, offset));
            offset += width;
        }
        if (offset != row.size()) throw new IllegalStateException("Doris 返回列数与查询投影不一致");
        return result;
    }
}
