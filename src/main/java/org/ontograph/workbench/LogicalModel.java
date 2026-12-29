package org.ontograph.workbench;

import java.util.*;

import org.ontograph.executor.sql.Query;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.ontograph.metadata.SourceRef;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;

/**
 * 工作台逻辑模型以UUID引用元素；技术名称和Doris绑定可留空，只有完整投影才允许发布。
 */
public record LogicalModel(Integer formatVersion, Map<String, Element> vertices, Map<String, Element> edges) {
    public LogicalModel {
        vertices = freeze(vertices);
        edges = freeze(edges);
    }

    public record Details(String name, String displayName, String description, String color, Double x, Double y,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String displayProperty) {
        public Details(String name, String displayName, String description, String color, Double x, Double y) {
            this(name, displayName, description, color, x, y, null);
        }
    }

    public record Property(String name, String column, String type, String description, String unit,
                           List<String> enumValues,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String displayName) {
        public Property {
            enumValues = list(enumValues);
        }

        public Property(String name, String column, String type, String description, String unit, List<String> enumValues) {
            this(name, column, type, description, unit, enumValues, null);
        }
    }

    public record CandidateKey(String name, List<String> columns) {
        public CandidateKey {
            columns = list(columns);
        }
    }

    public record Element(Details details, String table, List<String> idColumns, Map<String, Property> properties,
                          Map<String, CandidateKey> candidateKeys, String selectedKey, String from, String to,
                          List<String> sourceColumns, List<String> targetColumns, String identityParent,
                          String inherits, String cardinality,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = SourceRef.Segment.class) String catalog,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = SourceRef.Segment.class) String database) {
        public Element {
            idColumns = list(idColumns);
            properties = freeze(properties);
            candidateKeys = freeze(candidateKeys);
            sourceColumns = list(sourceColumns);
            targetColumns = list(targetColumns);
        }
    }

    record Projection(Schema schema, WorkbenchDocuments.Editor editor, List<DraftInspection.Issue> issues) {
    }

    private static <K, V> Map<K, V> freeze(Map<K, V> value) {
        return value == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }

    private static <T> List<T> list(List<T> value) {
        return value == null ? null : Collections.unmodifiableList(new ArrayList<>(value));
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static void text(String value, int max, String path) {
        require(value == null || value.length() <= max, path + "过长");
    }

    private static void id(String value, Set<String> ids) {
        SchemaPublication.validateId(value);
        require(ids.add(value), "逻辑元素、属性和候选键UUID必须在模型内唯一");
    }

    private static void reference(String value) {
        if (value != null && !value.isEmpty()) SchemaPublication.validateId(value);
    }

    private static boolean named(String value) {
        return value != null && value.matches("[A-Za-z_][A-Za-z_0-9]{0,127}");
    }

    private static List<String> columns(List<String> values) {
        return values == null ? List.of() : values;
    }

    private static void checkColumns(List<String> values) {
        require(values == null || values.size() <= 8, "逻辑模型键列最多8个分量");
        if (values != null) for (String value : values) {
            require(value != null, "键分量不能为null");
            text(value, 256, "键列");
        }
    }

    /**
     * 保存检查容器、类型和预算，不将未填写的名称/映射或悬空引用错误当作不可保存。
     */
    static void validate(LogicalModel model) {
        require(model != null && Objects.equals(model.formatVersion, 1) && model.vertices != null && model.edges != null, "logical必须使用formatVersion=1及vertices/edges对象");
        var ids = new HashSet<String>();
        for (boolean edge : List.of(false, true)) {
            var elements = edge ? model.edges : model.vertices;
            require(elements.size() <= 256, "逻辑模型每类最多256个元素");
            elements.forEach((key, element) -> {
                id(key, ids);
                require(element != null && element.details != null && element.properties != null && element.candidateKeys != null, "逻辑元素必须包含details、properties和candidateKeys对象");
                var d = element.details;
                text(d.name, 128, "技术名称");
                text(d.displayName, 128, "显示名称");
                text(d.description, 4000, "元素说明");
                text(d.displayProperty, 128, "画布显示属性");
                SourceRef.validateDraft(element.catalog, element.database, element.table, "logical." + key);
                text(element.table, 256, "源表");
                require(d.color == null || d.color.matches("#[0-9a-fA-F]{6}"), "颜色必须是六位十六进制");
                require(d.x == null && d.y == null || d.x != null && d.y != null && Double.isFinite(d.x) && Double.isFinite(d.y) && Math.abs(d.x) <= 100000 && Math.abs(d.y) <= 100000, "逻辑模型坐标不合法");
                checkColumns(element.idColumns);
                checkColumns(element.sourceColumns);
                checkColumns(element.targetColumns);
                reference(element.selectedKey);
                reference(element.from);
                reference(element.to);
                reference(element.identityParent);
                reference(element.inherits);
                require(element.cardinality == null || edge && Set.of("one-to-one", "one-to-many", "many-to-one", "many-to-many").contains(element.cardinality), "关系基数声明不合法");
                require(edge ? element.identityParent == null && element.inherits == null : element.from == null && element.to == null && columns(element.sourceColumns).isEmpty() && columns(element.targetColumns).isEmpty(), "逻辑点/边包含不适用的端点或继承字段");
                require(element.properties.size() <= 128 && element.candidateKeys.size() <= 16, "每元素最多128属性和16组候选业务键");
                element.properties.forEach((propertyId, p) -> {
                    id(propertyId, ids);
                    require(p != null, "逻辑属性不能为空");
                    text(p.name, 128, "属性技术名称");
                    text(p.displayName, 128, "属性显示名称");
                    text(p.column, 256, "源列");
                    text(p.description, 2000, "属性说明");
                    text(p.unit, 64, "单位");
                    require(p.type == null || Set.of("string", "integer", "decimal", "double", "boolean", "date", "datetime", "enum", "unknown").contains(p.type), "属性期望类型不合法");
                    require(p.enumValues == null || p.enumValues.size() <= 256, "枚举成员最多256项");
                    if (p.enumValues != null) {
                        var members = new HashSet<String>();
                        for (String member : p.enumValues) {
                            require(member != null && members.add(member), "枚举成员不能为null或重复");
                            text(member, 256, "枚举成员");
                        }
                    }
                    require(p.enumValues == null || p.enumValues.isEmpty() || "enum".equals(p.type), "非枚举属性不能声明枚举成员");
                });
                element.candidateKeys.forEach((candidateId, candidate) -> {
                    id(candidateId, ids);
                    require(candidate != null, "候选业务键不能为空");
                    text(candidate.name, 128, "业务键说明");
                    checkColumns(candidate.columns);
                });
            });
        }
    }

    /**
     * 不生成占位技术标签；缺失项逐UUID返回，发布必须同时检查这些问题。
     */
    static Projection project(LogicalModel model) {
        validate(model);
        var issues = new ArrayList<DraftInspection.Issue>();
        var vertexNames = names(model.vertices, "vertices", issues);
        var edgeNames = names(model.edges, "edges", issues);
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        var vertexEditor = new LinkedHashMap<String, WorkbenchDocuments.Appearance>();
        var edgeEditor = new LinkedHashMap<String, WorkbenchDocuments.Appearance>();
        var identities = new LinkedHashMap<String, String>();
        for (boolean edge : List.of(false, true))
            for (var entry : (edge ? model.edges : model.vertices).entrySet()) {
                String path = "logical." + (edge ? "edges." : "vertices.") + entry.getKey();
                var element = entry.getValue();
                String label = (edge ? edgeNames : vertexNames).get(entry.getKey());
                var properties = namesProperties(element.properties, path, issues);
                var mappingProperties = new LinkedHashMap<String, String>();
                var propertyInfo = new LinkedHashMap<String, WorkbenchDocuments.PropertyInfo>();
                for (var property : element.properties.entrySet()) {
                    String name = properties.get(property.getKey());
                    var value = property.getValue();
                    if (value.column == null || value.column.isBlank())
                        issue(issues, path + ".properties." + property.getKey() + ".column", "属性尚未绑定Doris源列");
                    if (name != null) {
                        mappingProperties.put(name, Objects.toString(value.column, ""));
                        propertyInfo.put(name, new WorkbenchDocuments.PropertyInfo(value.type, value.description, value.unit, value.enumValues, value.displayName));
                    }
                    if ("enum".equals(value.type) && (value.enumValues == null || value.enumValues.isEmpty()))
                        issue(issues, path + ".properties." + property.getKey() + ".enumValues", "枚举属性尚未声明成员");
                }
                var keys = columns(element.idColumns);
                if (element.selectedKey != null && !element.selectedKey.isEmpty()) {
                    var selected = element.candidateKeys.get(element.selectedKey);
                    if (selected == null) issue(issues, path + ".selectedKey", "所选候选业务键不存在");
                    else keys = columns(selected.columns);
                }
                if (keys.isEmpty()) issue(issues, path + ".idColumns", "尚未选择图身份键");
                if (element.table == null || element.table.isBlank())
                    issue(issues, path + ".table", "尚未绑定Doris表或视图");
                String from = edge ? vertexNames.get(element.from) : null, to = edge ? vertexNames.get(element.to) : null;
                if (edge && (from == null || to == null))
                    issue(issues, path + ".endpoints", "关系端点未选择、已删除或尚未配置有效技术名称");
                if (!edge) {
                    if (element.identityParent != null && !element.identityParent.isEmpty()) {
                        String primary = vertexNames.get(element.identityParent);
                        if (primary == null || primary.equals(label))
                            issue(issues, path + ".identityParent", "共享身份主标签缺失、未命名或指向自身");
                        if (label != null) identities.put(label, Objects.toString(primary, ""));
                    }
                    if (element.inherits != null && !element.inherits.isEmpty()) {
                        if (!model.vertices.containsKey(element.inherits) || entry.getKey().equals(element.inherits))
                            issue(issues, path + ".inherits", "继承说明引用缺失或指向自身");
                        var seen = new HashSet<String>();
                        String current = entry.getKey();
                        while (current != null && !current.isEmpty() && model.vertices.containsKey(current)) {
                            if (!seen.add(current)) {
                                issue(issues, path + ".inherits", "继承说明存在循环引用");
                                break;
                            }
                            current = model.vertices.get(current).inherits;
                        }
                    }
                }
                if (label == null) continue;
                var mapping = new Schema.Mapping(Objects.toString(element.table, ""), null, edge ? Objects.toString(from, "") : null, edge ? Objects.toString(to, "") : null,
                        null, null, mappingProperties, keys, edge ? columns(element.sourceColumns) : null, edge ? columns(element.targetColumns) : null,
                        element.catalog, element.database);
                var d = element.details;
                if (d.displayProperty != null && !d.displayProperty.isBlank()
                        && !mappingProperties.containsKey(d.displayProperty))
                    issue(issues, path + ".details.displayProperty", "画布显示属性必须引用已映射属性");
                var appearance = new WorkbenchDocuments.Appearance(d.displayName, d.description, d.color, d.x, d.y,
                        element.cardinality, d.displayProperty, propertyInfo);
                (edge ? edges : vertices).put(label, mapping);
                (edge ? edgeEditor : vertexEditor).put(label, appearance);
            }
        return new Projection(new Schema(vertices, edges, identities), new WorkbenchDocuments.Editor(vertexEditor, edgeEditor), List.copyOf(issues));
    }

    private static Map<String, String> names(Map<String, Element> elements, String kind, List<DraftInspection.Issue> issues) {
        var result = new LinkedHashMap<String, String>();
        var counts = new HashMap<String, Integer>();
        elements.values().forEach(value -> {
            if (named(value.details.name)) counts.merge(value.details.name, 1, Integer::sum);
        });
        elements.forEach((id, element) -> {
            String name = element.details.name;
            if (!named(name) || counts.getOrDefault(name, 0) != 1)
                issue(issues, "logical." + kind + "." + id + ".details.name", "技术名称未填写、不合法或在同类中重复");
            else result.put(id, name);
        });
        return result;
    }

    private static Map<String, String> namesProperties(Map<String, Property> properties, String path, List<DraftInspection.Issue> issues) {
        var result = new LinkedHashMap<String, String>();
        var counts = new HashMap<String, Integer>();
        properties.values().forEach(value -> {
            if (named(value.name)) counts.merge(value.name, 1, Integer::sum);
        });
        properties.forEach((id, property) -> {
            if (!named(property.name) || counts.getOrDefault(property.name, 0) != 1)
                issue(issues, path + ".properties." + id + ".name", "属性技术名称未填写、不合法或重复");
            else result.put(id, property.name);
        });
        return result;
    }

    private static void issue(List<DraftInspection.Issue> issues, String path, String message) {
        issues.add(new DraftInspection.Issue(path, "INCOMPLETE_LOGICAL_MODEL", message));
    }

    public static DraftInspection.Report report(WorkbenchDocuments.Draft draft, DraftInspection.Report physical) {
        if (draft.logical() == null) return physical;
        var logical = project(draft.logical());
        var issues = new ArrayList<>(physical.issues());
        issues.addAll(logical.issues);
        var budget = new Query.ResultBudget();
        for (var issue : issues) budget.addRow(List.of(issue.path(), issue.code(), issue.message()));
        return new DraftInspection.Report(physical.valid() && logical.issues.isEmpty(), physical.checkedAt(), physical.elapsedMs(), issues, physical.elements());
    }

    static void requirePublishable(WorkbenchDocuments.Draft draft) {
        if (draft.logical() != null) {
            var issues = project(draft.logical()).issues;
            if (!issues.isEmpty())
                throw new IllegalArgumentException(issues.getFirst().path() + "：" + issues.getFirst().message());
        }
    }
}
