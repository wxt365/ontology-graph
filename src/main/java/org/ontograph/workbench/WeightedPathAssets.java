package org.ontograph.workbench;

import java.util.*;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.WeightedShortestPathProcedure;

/** 3B查询资产的专用参数和读取能力合同。 */
public final class WeightedPathAssets {
    public static final String CAPABILITY = "weighted-path-assets-v1";
    private WeightedPathAssets() {}

    public static WeightedShortestPathProcedure.Options validateValue(Object value) {
        return WeightedShortestPathProcedure.options(value, Query.ExecutionLimits.DEFAULT);
    }

    static Map<String, Object> snapshot(Object value) {
        var o = validateValue(value);
        return Map.of("mappingVersion", o.mappingVersion(), "source", endpoint(o.source()), "target", endpoint(o.target()),
                "relationshipType", o.relationshipType(), "direction", o.direction().name(), "weightProperty", o.weightProperty());
    }

    private static Map<String, Object> endpoint(WeightedShortestPathProcedure.Endpoint e) {
        return e.label() == null ? Map.of("elementId", e.elementId()) : Map.of("elementId", e.elementId(), "label", e.label());
    }

    static void declaration(QueryAssets.Content content) {
        boolean specialized = content.parameters().values().stream().anyMatch(v -> v.type() == QueryAssets.Type.WEIGHTED_PATH_OPTIONS);
        if (!specialized) return;
        var call = CypherSyntax.parse(content.cypher()).statement().procedureQuery();
        if (call == null || !WeightedShortestPathProcedure.matches(call) || content.parameters().size() != 1)
            throw new IllegalArgumentException("WEIGHTED_PATH_OPTIONS仅用于独立的algo.weightedShortestPath过程");
        var parameter = content.parameters().get(call.argument.getText().substring(1));
        if (parameter == null || parameter.type() != QueryAssets.Type.WEIGHTED_PATH_OPTIONS
                || !Boolean.TRUE.equals(parameter.required()) || parameter.defaultJson() == null)
            throw new IllegalArgumentException("加权路径须声明唯一必填的WEIGHTED_PATH_OPTIONS参数及完整默认值");
    }

    public static Schema bindings(Schema schema, WeightedShortestPathProcedure.Options options) {
        var edge = schema.edges().get(options.relationshipType());
        if (edge == null || !edge.properties().containsKey(options.weightProperty()))
            throw new IllegalArgumentException("关系类型或权重属性不存在");
        var vertices = new TreeMap<String, Schema.Mapping>();
        vertices.put(edge.from(), schema.vertices().get(edge.from())); vertices.put(edge.to(), schema.vertices().get(edge.to()));
        var selected = new Schema.Mapping(edge.table(), edge.id(), edge.from(), edge.to(), edge.src(), edge.dst(),
                Map.of(options.weightProperty(), edge.properties().get(options.weightProperty())));
        return new Schema(vertices, Map.of(options.relationshipType(), selected), schema.identityLabels());
    }
}
