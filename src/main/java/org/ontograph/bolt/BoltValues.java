package org.ontograph.bolt;

import java.math.*;
import java.util.*;

import org.neo4j.values.AnyValue;
import org.neo4j.values.storable.Values;
import org.neo4j.values.virtual.*;

import org.ontograph.model.GraphValue;

/**
 * 将项目结果转换为官方图值，由官方模块按协议编码。整数旧身份仅在一次查询中有效。
 */
final class BoltValues {
    private final Map<String, Long> ids = new HashMap<>();

    private long id(String elementId) {
        return ids.computeIfAbsent(elementId, ignored -> (long) ids.size());
    }

    private MapValue properties(Map<String, Object> properties) {
        // 键值在同一次遍历中对齐，避免大结果中为每个图元素创建流和中间数组。
        var keys = new String[properties.size()];
        var values = new AnyValue[keys.length];
        int index = 0;
        for (var entry : properties.entrySet()) {
            keys[index] = entry.getKey();
            values[index++] = value(entry.getValue());
        }
        return VirtualValues.map(keys, values);
    }

    AnyValue value(Object value) {
        if (value instanceof GraphValue.Vertex vertex)
            return VirtualValues.nodeValue(id(vertex.elementId()), vertex.elementId(),
                    Values.stringArray(vertex.labels().toArray(String[]::new)), properties(vertex.properties()));
        if (value instanceof GraphValue.Edge edge)
            return VirtualValues.relationshipValue(id(edge.elementId()), edge.elementId(),
                    VirtualValues.node(id(edge.source()), edge.source()), VirtualValues.node(id(edge.target()), edge.target()),
                    Values.stringValue(edge.label()), properties(edge.properties()));
        if (value instanceof GraphValue.Path path) {
            for (int i = 0; i < path.edges().size(); i++) {
                var edge = path.edges().get(i);
                String a = path.vertices().get(i).elementId(), b = path.vertices().get(i + 1).elementId();
                if (!(edge.source().equals(a) && edge.target().equals(b) || edge.source().equals(b) && edge.target().equals(a)))
                    throw new IllegalArgumentException("路径与关系端点不一致");
            }
            return VirtualValues.path(path.vertices().stream().map(v -> (NodeValue) value(v)).toArray(NodeValue[]::new),
                    path.edges().stream().map(e -> (RelationshipValue) value(e)).toArray(RelationshipValue[]::new));
        }
        // 异步作业收据/结果页使用有界嵌套Map；键必须为文本，值沿用同一官方编码器。
        if (value instanceof Map<?, ?> map) {
            var properties = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("Bolt映射键必须为文本");
                properties.put(key, entry.getValue());
            }
            return properties(properties);
        }
        if (value instanceof BigDecimal decimal) return Values.stringValue(decimal.toString());
        if (value instanceof BigInteger integer)
            return integer.bitLength() < 64 ? Values.longValue(integer.longValueExact()) : Values.stringValue(integer.toString());
        if (value instanceof List<?> list)
            return VirtualValues.list(list.stream().map(this::value).toArray(AnyValue[]::new));
        return Values.of(value);
    }
}
