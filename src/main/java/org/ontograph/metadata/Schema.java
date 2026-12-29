package org.ontograph.metadata;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

/**
 * 描述图标签与 Doris 表或视图的映射。
 * identityLabels 将子标签归入同一顶点身份，例如 Comment 与 Message 通过相同 ID 共享身份。
 */
public record Schema(Map<String, Mapping> vertices, Map<String, Mapping> edges, Map<String, String> identityLabels) {
    public Schema {
        // 发布后必须持有独立快照，不能让调用方修改原 Map 改变正在执行的查询。
        vertices = snapshot(vertices);
        edges = snapshot(edges);
        identityLabels = identityLabels == null ? Map.of() : snapshot(identityLabels);
    }

    public Schema(Map<String, Mapping> vertices, Map<String, Mapping> edges) {
        this(vertices, edges, Map.of());
    }

    public boolean qualified() {
        return java.util.stream.Stream.concat(vertices.values().stream(), edges.values().stream())
                .anyMatch(mapping -> mapping.catalog != null || mapping.database != null);
    }

    public String identityLabel(String label) {
        return identityLabels.getOrDefault(label, label);
    }

    /**
     * 单列字段保持兼容；复合键按数组顺序对应，不能同时指定两种形式。
     */
    public record Mapping(String table, String id, String from, String to, String src, String dst,
                          Map<String, String> properties,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<String> idColumns,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<String> srcColumns,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<String> dstColumns,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = SourceRef.Segment.class) String catalog,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = SourceRef.Segment.class) String database) {
        public Mapping {
            properties = snapshot(properties);
            idColumns = listSnapshot(idColumns);
            srcColumns = listSnapshot(srcColumns);
            dstColumns = listSnapshot(dstColumns);
        }

        public SourceRef source() {
            return new SourceRef(catalog, database, table);
        }

        public List<String> ids() {
            return idColumns == null ? id == null ? List.of() : List.of(id) : idColumns;
        }

        public List<String> sources() {
            return srcColumns == null ? src == null ? List.of() : List.of(src) : srcColumns;
        }

        public List<String> targets() {
            return dstColumns == null ? dst == null ? List.of() : List.of(dst) : dstColumns;
        }

        public Mapping withProperties(Map<String, String> selected) {
            return new Mapping(table, id, from, to, src, dst, selected, idColumns, srcColumns, dstColumns, catalog, database);
        }
    }

    private static <T> List<T> listSnapshot(List<T> values) {
        return values == null ? null : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(values));
    }

    private static <K, V> Map<K, V> snapshot(Map<K, V> values) {
        // 保留 null 以便 validate 给出精确的字段路径，而非在构造时抛空指针异常。
        return values == null ? null : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(values));
    }

    public static String ident(String name) {
        // JDBC 占位符只绑定值，拼接表名和列名之前须通过标识符校验。
        if (name == null || !name.matches("[A-Za-z_][A-Za-z_0-9]*"))
            throw new IllegalArgumentException("无效的映射标识符 " + name);
        return "`" + name + "`";
    }

    public static Schema load(Path file) throws IOException {
        Schema schema = strictMapper(new ObjectMapper()).readValue(file.toFile(), Schema.class);
        return validate(schema);
    }

    /**
     * 命令行与本地映射文件也执行严格类型检查，避免绕过 HTTP 的结构校验。
     */
    public static ObjectMapper strictMapper(ObjectMapper source) {
        var mapper = source.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Integer)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        mapper.coercionConfigFor(LogicalType.Float)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        return mapper;
    }

    /**
     * 校验结构、标识符和标签引用。Doris 表列校验在发布流程中继续执行。
     */
    public static Schema validate(Schema schema) {
        if (schema == null) throw new IllegalArgumentException("schema 必须是 JSON 对象");
        if (schema.vertices == null || schema.vertices.isEmpty())
            throw new IllegalArgumentException("vertices 必须是非空对象");
        if (schema.edges == null) throw new IllegalArgumentException("edges 必须是对象，可为空对象");
        schema.vertices.forEach((label, vertex) -> {
            String path = "vertices." + label;
            validate(label, vertex, path);
            if (vertex.from != null || vertex.to != null || vertex.src != null || vertex.dst != null || vertex.srcColumns != null || vertex.dstColumns != null)
                throw new IllegalArgumentException(path + " 是顶点映射，不能包含 from、to、src、dst");
        });
        schema.identityLabels.forEach((label, identity) -> {
            if (label == null || identity == null || !schema.vertices.containsKey(label)
                    || !schema.vertices.containsKey(identity) || schema.identityLabels.containsKey(identity))
                throw new IllegalArgumentException("identityLabels." + label + " 必须指向已定义的主标签，不能自引用或形成引用链");
            if (schema.vertices.get(label).ids().size() != schema.vertices.get(identity).ids().size())
                throw new IllegalArgumentException("identityLabels." + label + " 的键分量数必须与主标签一致");
        });
        schema.edges.forEach((name, edge) -> {
            String path = "edges." + name;
            validate(name, edge, path);
            validateIdentifier(edge.from, path + ".from");
            validateIdentifier(edge.to, path + ".to");
            if (!schema.vertices.containsKey(edge.from))
                throw new IllegalArgumentException(path + ".from 引用了未定义的顶点标签 " + edge.from);
            if (!schema.vertices.containsKey(edge.to))
                throw new IllegalArgumentException(path + ".to 引用了未定义的顶点标签 " + edge.to);
            validateKey(edge.src, edge.srcColumns, path + ".src", path + ".srcColumns");
            validateKey(edge.dst, edge.dstColumns, path + ".dst", path + ".dstColumns");
            if (edge.sources().size() != schema.vertices.get(edge.from).ids().size()
                    || edge.targets().size() != schema.vertices.get(edge.to).ids().size())
                throw new IllegalArgumentException(path + " 的端点键分量数必须与对应顶点一致");
        });
        return schema;
    }

    private static void validate(String label, Mapping element, String path) {
        validateIdentifier(label, path);
        if (element == null) throw new IllegalArgumentException(path + " 必须是映射对象");
        SourceRef.validateLocation(element.catalog, element.database, path);
        validateIdentifier(element.table, path + ".table");
        validateKey(element.id, element.idColumns, path + ".id", path + ".idColumns");
        if (element.properties == null) throw new IllegalArgumentException(path + ".properties 必须是对象，可为空对象");
        element.properties.forEach((name, column) -> {
            validateIdentifier(name, path + ".properties." + name);
            validateIdentifier(column, path + ".properties." + name);
        });
    }

    private static void validateKey(String single, List<String> columns, String oldPath, String newPath) {
        if (columns == null) {
            validateIdentifier(single, oldPath);
            return;
        }
        if (single != null) throw new IllegalArgumentException(oldPath + " 与 " + newPath + " 只能指定一种");
        if (columns.isEmpty() || columns.size() > 8)
            throw new IllegalArgumentException(newPath + " 必须包含 1～8 个列名");
        var unique = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (int index = 0; index < columns.size(); index++) {
            String column = columns.get(index);
            validateIdentifier(column, newPath + "[" + index + "]");
            if (!unique.add(column)) throw new IllegalArgumentException(newPath + " 不能重复引用同一列");
        }
    }

    static void validateIdentifier(String value, String path) {
        if (value == null || !value.matches("[A-Za-z_][A-Za-z_0-9]*"))
            throw new IllegalArgumentException(path + " 必须是字母或下划线开头、仅含字母数字及下划线的非空字符串");
    }
}
