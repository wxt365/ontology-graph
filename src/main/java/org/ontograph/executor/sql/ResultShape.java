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
            return 1 + types.stream().mapToInt(type -> type.width(edge)).sum();
        }

        public Object read(List<Object> row, int offset) throws SQLException {
            String label = (String) row.get(offset++);
            for (var type : types) {
                if (!type.label.equals(label)) {
                    offset += type.width(edge);
                    continue;
                }
                Object id = GraphKey.read(row, offset, type.mapping.ids().size(), false);
                offset += type.mapping.ids().size();
                String source = null, target = null;
                if (edge) {
                    source = GraphValue.elementId(false, schema.identityLabel(type.mapping.from()), GraphKey.read(row, offset, type.mapping.sources().size(), false));
                    offset += type.mapping.sources().size();
                    target = GraphValue.elementId(false, schema.identityLabel(type.mapping.to()), GraphKey.read(row, offset, type.mapping.targets().size(), false));
                    offset += type.mapping.targets().size();
                }
                var properties = new LinkedHashMap<String, Object>();
                for (String name : type.mapping.properties().keySet()) {
                    Object value = row.get(offset++);
                    // Cypher 图元素的空属性视为不存在，独立属性投影仍保留 null。
                    if (value != null) properties.put(name, value);
                }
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
        if (row.size() != columns.stream().mapToInt(Column::width).sum())
            throw new IllegalStateException("Doris 返回列数与查询投影不一致");
        var result = new ArrayList<Object>();
        int offset = 0;
        for (var column : columns) {
            result.add(column.read(row, offset));
            offset += column.width();
        }
        return result;
    }
}
