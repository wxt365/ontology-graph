package org.ontograph.model;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 查询返回的图元素快照。elementId 在图内由元素种类、身份标签及源 ID 无损编码得到。
 */
public sealed interface GraphValue {
    record Vertex(String elementId, String id, List<String> labels,
                  Map<String, Object> properties) implements GraphValue {
        public Vertex {
            labels = List.copyOf(labels);
            properties = freezeProperties(properties);
        }

        @JsonProperty("type")
        public String type() {
            return "vertex";
        }
    }

    /**
     * source、target 始终表示源表中的真实边方向，不随查询的遍历方向翻转。
     */
    record Edge(String elementId, String id, String label, String source, String target,
                Map<String, Object> properties) implements GraphValue {
        public Edge {
            properties = freezeProperties(properties);
        }

        @JsonProperty("type")
        public String type() {
            return "edge";
        }
    }

    /**
     * vertices 按遍历顺序排列，允许重复顶点；edges 保留真实方向。
     */
    record Path(List<Vertex> vertices, List<Edge> edges) implements GraphValue {
        public Path {
            vertices = List.copyOf(vertices);
            edges = List.copyOf(edges);
            if (vertices.size() != edges.size() + 1)
                throw new IllegalArgumentException("路径顶点数必须等于边数加一");
        }

        @JsonProperty("type")
        public String type() {
            return "path";
        }
    }

    /** 零个或单个非空属性无需分配有序散列表。多个属性继续保留投影列序。 */
    private static Map<String, Object> freezeProperties(Map<String, Object> properties) {
        if (properties.isEmpty()) return Map.of();
        if (properties.size() == 1) {
            var item = properties.entrySet().iterator().next();
            if (item.getKey() != null && item.getValue() != null) return Map.copyOf(properties);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    static String sourceId(Object id) {
        if (id instanceof GraphKey.Tuple tuple) return tuple.identity();
        if (id instanceof BigDecimal number) return number.stripTrailingZeros().toPlainString();
        if (!(id instanceof String || id instanceof Number))
            throw new IllegalArgumentException("图元素 ID 必须是数值或字符串");
        return id.toString();
    }

    static String elementId(boolean edge, String label, Object id) {
        return (id instanceof GraphKey.Tuple ? edge ? "e2:" : "v2:" : edge ? "e:" : "v:") + label + ":" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sourceId(id).getBytes(StandardCharsets.UTF_8));
    }
}
