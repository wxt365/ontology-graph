package org.ontograph.analysis;

import java.util.*;

import org.ontograph.metadata.Schema;

/** 显式且可复核的投影描述；源版本说明是调用方声明，不是Doris快照凭据。 */
public record WccProjection(long mappingVersion, List<String> vertexLabels, List<String> relationshipTypes,
                            String sourceVersion) {
    private static final int MAX_TYPES = 32;

    public WccProjection {
        if (mappingVersion < 1) throw new IllegalArgumentException("mappingVersion必须为正整数");
        vertexLabels = labels(vertexLabels, "vertexLabels", false);
        relationshipTypes = labels(relationshipTypes, "relationshipTypes", true);
        if (sourceVersion != null && (sourceVersion.isBlank() || sourceVersion.length() > 256))
            throw new IllegalArgumentException("sourceVersion是可选的1..256字符源版本说明");
    }

    private static List<String> labels(List<String> labels, String title, boolean allowEmpty) {
        if (labels == null || !allowEmpty && labels.isEmpty() || labels.size() > MAX_TYPES)
            throw new IllegalArgumentException(title + "必须显式提供" + (allowEmpty ? "0" : "1") + "..32个不同标签");
        var distinct = new TreeSet<String>();
        for (String label : labels) {
            Schema.ident(label);
            if (!distinct.add(label)) throw new IllegalArgumentException(title + "不能重复");
        }
        return List.copyOf(distinct);
    }

    /** 只依赖选中映射的身份/端点，不读取无关业务属性。 */
    public Schema bindings(Schema original) {
        var vertices = new TreeMap<String, Schema.Mapping>();
        var edges = new TreeMap<String, Schema.Mapping>();
        for (String label : vertexLabels) {
            if (!original.vertices().containsKey(label)) throw new IllegalArgumentException("顶点标签不存在：" + label);
            vertices.put(label, original.vertices().get(label).withProperties(Map.of()));
            String identity = original.identityLabel(label);
            vertices.put(identity, original.vertices().get(identity).withProperties(Map.of()));
        }
        var identities = new TreeSet<String>();
        vertexLabels.forEach(label -> identities.add(original.identityLabel(label)));
        for (String type : relationshipTypes) {
            var mapping = original.edges().get(type);
            if (mapping == null) throw new IllegalArgumentException("关系类型不存在：" + type);
            if (!identities.contains(original.identityLabel(mapping.from())) || !identities.contains(original.identityLabel(mapping.to())))
                throw new IllegalArgumentException("所选顶点范围须包含关系两端的主身份域：" + type);
            edges.put(type, mapping.withProperties(Map.of()));
            for (String label : List.of(mapping.from(), mapping.to()))
                vertices.put(label, original.vertices().get(label).withProperties(Map.of()));
        }
        var aliases = new TreeMap<String, String>();
        vertices.keySet().forEach(label -> {
            if (!original.identityLabel(label).equals(label)) aliases.put(label, original.identityLabel(label));
        });
        return new Schema(vertices, edges, aliases);
    }
}
