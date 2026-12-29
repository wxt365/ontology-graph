package org.ontograph.workbench;

import java.util.*;

import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.exploration.ReachabilityExploration;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.ReachabilityProcedure;

/** 多源过程的持久参数合同；不开放任意JSON对象，不依赖部署时的可调预算读取历史。 */
public final class ReachabilityAssets {
    public static final String CAPABILITY = "reachability-assets-v1";
    // 仅用于文档结构校验，取配置允许的最大起点数；执行仍使用实例的实际配置。
    private static final ReachabilityLimits DOCUMENT_LIMITS = new ReachabilityLimits(1000, 100000, 100000, 512, 5000);

    private ReachabilityAssets() {
    }

    public static ReachabilityProcedure.Options validateValue(Object value) {
        return ReachabilityProcedure.options(value, DOCUMENT_LIMITS, 4096, Query.ExecutionLimits.DEFAULT);
    }

    /** 参数输入整体替换options，不做递归合并；返回快照，避免调用方随后修改嵌套容器。 */
    static Map<String, Object> snapshot(Object value) {
        var options = validateValue(value);
        var sources = options.sources().stream().map(source -> source.label() == null
                ? Map.<String, Object>of("elementId", source.elementId())
                : Map.<String, Object>of("elementId", source.elementId(), "label", source.label())).toList();
        return Map.of("mappingVersion", options.mappingVersion(), "sources", sources,
                "direction", options.direction().name(), "relationshipTypes", options.relationshipTypes(),
                "maxHops", options.maxHops());
    }

    /** 专用类型必须对应唯一的固定过程参数，并提供可用于依赖分析的完整默认值。 */
    static void declaration(QueryAssets.Content content) {
        boolean specialized = content.parameters().values().stream()
                .anyMatch(value -> value.type() == QueryAssets.Type.REACHABILITY_OPTIONS);
        if (!specialized) return;
        var call = CypherSyntax.parse(content.cypher()).statement().procedureQuery();
        if (call == null || !"algo".equalsIgnoreCase(call.namespace.getText())
                || !"reachability".equalsIgnoreCase(call.procedure.getText()) || content.parameters().size() != 1)
            throw new IllegalArgumentException("REACHABILITY_OPTIONS仅用于独立的algo.reachability过程");
        var parameter = content.parameters().get(call.argument.getText().substring(1));
        if (parameter == null || parameter.type() != QueryAssets.Type.REACHABILITY_OPTIONS
                || !Boolean.TRUE.equals(parameter.required()) || parameter.defaultJson() == null)
            throw new IllegalArgumentException("影响范围须声明唯一必填的REACHABILITY_OPTIONS参数及完整默认值");
    }

    /** 依赖仅含实际读取的身份/端点，属性不参与范围计算；全部关系时保留完整类型集合。 */
    public static Schema bindings(String graph, Schema schema, ReachabilityProcedure.Options options) {
        var selected = ReachabilityExploration.prepare(graph, schema, options).schema();
        return new Schema(keys(selected.vertices()), keys(selected.edges()), selected.identityLabels());
    }

    private static Map<String, Schema.Mapping> keys(Map<String, Schema.Mapping> mappings) {
        var result = new TreeMap<String, Schema.Mapping>();
        mappings.forEach((label, mapping) -> result.put(label, new Schema.Mapping(mapping.table(), null,
                mapping.from(), mapping.to(), null, null, Map.of(), mapping.ids(),
                mapping.sources().isEmpty() ? null : mapping.sources(),
                mapping.targets().isEmpty() ? null : mapping.targets(),
                    mapping.catalog(), mapping.database())));
        return result;
    }
}
