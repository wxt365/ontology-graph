package org.ontograph.workbench;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import com.fasterxml.jackson.databind.*;

import org.ontograph.metadata.Schema;

/**
 * 保存查询的参数合同、映射依赖与不可变修订；不保存业务查询结果。
 */
public final class QueryAssets {
    private QueryAssets() {
    }

    public enum Type {STRING, INTEGER, DECIMAL, STRING_LIST, NUMBER_LIST, REACHABILITY_OPTIONS, WEIGHTED_PATH_OPTIONS, JACCARD_OPTIONS, CYCLE_OPTIONS}

    /**
     * defaultJson 是单个 JSON 值的原文，避免 DECIMAL/LARGEINT 经通用 Object 解析失真。
     */
    public record Parameter(Type type, Boolean required, String defaultJson) {
    }

    public record Content(String name, String description, String cypher, Map<String, Parameter> parameters) {
        public Content {
            if (parameters != null) parameters = Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        }
    }

    public record Validation(long mappingVersion, Schema bindings, Map<String, Map<String, String>> columnTypes) {
        public Validation {
            if (columnTypes != null) {
                var copy = new TreeMap<String, Map<String, String>>();
                columnTypes.forEach((table, columns) -> copy.put(table, Collections.unmodifiableMap(new TreeMap<>(columns))));
                columnTypes = Collections.unmodifiableMap(copy);
            }
        }
    }

    public record Revision(String id, long revision, String savedAt, Content content, Validation validation) {
    }

    public record Summary(String id, long revision, String savedAt, String name, long mappingVersion) {
    }

    public record Page(List<Summary> items, String nextAfter) {
    }

    public record History(List<Summary> items, Long nextBefore) {
    }

    /**
     * 只有读取到通过摘要/身份校验的到期凭据才使用该错误；普通缺失仍走IOException。
     */
    public static final class RevisionExpired extends RuntimeException {
        public RevisionExpired() {
            super("查询修订已到期，无法读取或执行，请选择其他修订");
        }
    }

    public enum Status {READY, REVIEW_REQUIRED, NEEDS_REPAIR}

    public record Inspection(String id, long revision, long mappingVersion, Status status, String message,
                             String bindingDigest, Validation previous, Validation current) {
    }

    public static final class ReviewRequired extends RuntimeException {
        public ReviewRequired(String message) {
            super(message);
        }
    }

    public static ObjectMapper mapper(ObjectMapper source) {
        var mapper = Schema.strictMapper(source).enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        mapper.coercionConfigFor(com.fasterxml.jackson.databind.type.LogicalType.Boolean)
                .setCoercion(com.fasterxml.jackson.databind.cfg.CoercionInputShape.String, com.fasterxml.jackson.databind.cfg.CoercionAction.Fail)
                .setCoercion(com.fasterxml.jackson.databind.cfg.CoercionInputShape.Integer, com.fasterxml.jackson.databind.cfg.CoercionAction.Fail)
                .setCoercion(com.fasterxml.jackson.databind.cfg.CoercionInputShape.Float, com.fasterxml.jackson.databind.cfg.CoercionAction.Fail);
        return mapper;
    }

    static void validate(Content content, ObjectMapper json) {
        require(content != null, "查询资产不能为空");
        text(content.name, 128, true, "查询名称");
        text(content.description, 4000, false, "查询说明");
        text(content.cypher, 65536, true, "Cypher");
        require(content.parameters != null && content.parameters.size() <= 128, "参数定义必须为不超过128项的对象");
        content.parameters.forEach((name, definition) -> {
            require(name != null && name.matches("[A-Za-z_][A-Za-z_0-9]{0,127}"), "参数名称不合法");
            require(definition != null && definition.type != null && definition.required != null, "参数必须声明 type 和 required");
            if (definition.defaultJson != null) {
                text(definition.defaultJson, 65536, true, "默认值JSON");
                check(definition.type, value(json, definition.defaultJson), name);
            }
        });
        ReachabilityAssets.declaration(content);
        WeightedPathAssets.declaration(content);
        LocalAnalysisAssets.declaration(content);
        resolve(content, Map.of(), json, true);
    }

    static Map<String, Object> supplied(ObjectMapper json, String source) {
        if (source == null) return Map.of();
        text(source, 65536, true, "参数JSON");
        Object value = value(json, source);
        require(value instanceof Map<?, ?>, "参数必须为JSON对象");
        @SuppressWarnings("unchecked") var map = (Map<String, Object>) value;
        require(map.size() <= 128, "参数最多128项");
        return map;
    }

    static Map<String, Object> resolve(Content content, Map<String, Object> supplied, ObjectMapper json, boolean planning) {
        var result = new LinkedHashMap<String, Object>();
        for (String name : supplied.keySet()) require(content.parameters.containsKey(name), "未声明的参数 " + name);
        int count = 0;
        for (var entry : content.parameters.entrySet()) {
            String name = entry.getKey();
            var definition = entry.getValue();
            Object value;
            if (supplied.containsKey(name)) value = supplied.get(name);
            else if (definition.defaultJson != null) value = value(json, definition.defaultJson);
            else if (planning) value = switch (definition.type) {
                case STRING -> "";
                case INTEGER, DECIMAL -> BigDecimal.ZERO;
                case STRING_LIST, NUMBER_LIST -> List.of();
                case REACHABILITY_OPTIONS, WEIGHTED_PATH_OPTIONS, JACCARD_OPTIONS, CYCLE_OPTIONS -> throw new IllegalArgumentException("算法参数须提供完整默认值");
            };
            else {
                require(!definition.required, "缺少必填参数 " + name);
                continue;
            }
            check(definition.type, value, name);
            if (definition.type == Type.REACHABILITY_OPTIONS) value = ReachabilityAssets.snapshot(value);
            if (definition.type == Type.WEIGHTED_PATH_OPTIONS) value = WeightedPathAssets.snapshot(value);
            if (LocalAnalysisAssets.kind(definition.type) != null)
                value = LocalAnalysisAssets.snapshot(LocalAnalysisAssets.kind(definition.type), value);
            count += value instanceof List<?> list ? list.size() : 1;
            require(count <= 4096, "参数值最多4096个");
            result.put(name, value);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Object value(ObjectMapper json, String source) {
        try {
            return mapper(json).readValue(source, Object.class);
        } catch (IOException error) {
            throw new IllegalArgumentException("参数JSON格式不合法", error);
        }
    }

    private static void check(Type type, Object value, String name) {
        // 文档读写只检查类型；resolve统一约束总值数，当前IN上限由编译器在保存/分析/执行时校验。
        // 避免部署调低上限后，已经保存的历史修订被误判为损坏而无法读取。
        boolean valid = switch (type) {
            case STRING -> value instanceof String;
            case INTEGER ->
                    value instanceof Number && new BigDecimal(value.toString()).stripTrailingZeros().scale() <= 0;
            case DECIMAL -> value instanceof Number;
            case STRING_LIST ->
                    value instanceof List<?> list && list.stream().allMatch(String.class::isInstance);
            case NUMBER_LIST ->
                    value instanceof List<?> list && list.stream().allMatch(Number.class::isInstance);
            case REACHABILITY_OPTIONS -> {
                ReachabilityAssets.validateValue(value);
                yield true;
            }
            case JACCARD_OPTIONS, CYCLE_OPTIONS -> {
                LocalAnalysisAssets.validate(LocalAnalysisAssets.kind(type), value);
                yield true;
            }
            case WEIGHTED_PATH_OPTIONS -> {
                WeightedPathAssets.validateValue(value);
                yield true;
            }
        };
        require(valid, "参数 " + name + " 不符合 " + type + "，不执行隐式类型转换");
    }

    public static void names(Content content, Set<String> used) {
        require(content.parameters.keySet().equals(used), "参数定义必须与Cypher引用完全一致，引用为 " + used);
    }

    static Summary summary(Revision revision) {
        return new Summary(revision.id, revision.revision, revision.savedAt, revision.content.name, revision.validation.mappingVersion);
    }

    private static void text(String value, int max, boolean required, String name) {
        require(value == null ? !required : value.length() <= max && (!required || !value.isBlank()), name + "长度或内容不合法");
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
