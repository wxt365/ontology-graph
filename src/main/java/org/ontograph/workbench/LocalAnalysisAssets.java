package org.ontograph.workbench;

import java.util.*;

import org.ontograph.executor.sql.Query;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.LocalGraphProcedures;
import org.ontograph.planner.LocalGraphProcedures.Kind;

/** 3C持久参数的专用类型及能力门槛；读取历史使用结构硬界限，不依赖运行额度。 */
public final class LocalAnalysisAssets {
    public static final String CAPABILITY = "local-graph-analysis-assets-v1";
    private LocalAnalysisAssets() {}

    public static Kind kind(QueryAssets.Type type) {
        return switch (type) {
            case JACCARD_OPTIONS -> Kind.JACCARD;
            case CYCLE_OPTIONS -> Kind.CYCLE;
            default -> null;
        };
    }

    public static LocalGraphProcedures.Options validate(Kind kind, Object value) {
        return LocalGraphProcedures.options(kind, value, Query.ExecutionLimits.DEFAULT);
    }

    /** 卡片未读取绑定修订时，仍只容许两种明确结构，拒绝任意JSON对象。 */
    static Kind objectKind(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("pairs")) return Kind.JACCARD;
            if (map.containsKey("vertices")) return Kind.CYCLE;
        }
        return null;
    }

    static Map<String, Object> snapshot(Kind kind, Object value) {
        var options = validate(kind, value);
        if (kind == Kind.CYCLE) return Map.of("mappingVersion", options.mappingVersion(),
                "vertices", options.vertices().stream().map(LocalAnalysisAssets::endpoint).toList(),
                "relationshipTypes", options.relationshipTypes());
        return Map.of("mappingVersion", options.mappingVersion(), "direction", options.direction(),
                "relationshipTypes", options.relationshipTypes(),
                "pairs", options.pairs().stream().map(pair -> Map.of("left", endpoint(pair.left()),
                        "right", endpoint(pair.right()))).toList());
    }

    private static Map<String, Object> endpoint(LocalGraphProcedures.Endpoint value) {
        return value.label() == null ? Map.of("elementId", value.elementId())
                : Map.of("elementId", value.elementId(), "label", value.label());
    }

    static void declaration(QueryAssets.Content content) {
        boolean specialized = content.parameters().values().stream().anyMatch(value -> kind(value.type()) != null);
        if (!specialized && !content.cypher().stripLeading().regionMatches(true, 0, "CALL", 0, 4)) return;
        var call = CypherSyntax.parse(content.cypher()).statement().procedureQuery();
        Kind procedure = LocalGraphProcedures.kind(call);
        if (!specialized && procedure == null) return;
        if (procedure == null || content.parameters().size() != 1)
            throw new IllegalArgumentException("3C专用类型仅用于独立的同类固定过程");
        var parameter = content.parameters().get(call.argument.getText().substring(1));
        if (parameter == null || kind(parameter.type()) != procedure || !Boolean.TRUE.equals(parameter.required())
                || parameter.defaultJson() == null)
            throw new IllegalArgumentException("3C过程须声明唯一同名、同类、必填的参数并提供完整默认值");
    }
}
