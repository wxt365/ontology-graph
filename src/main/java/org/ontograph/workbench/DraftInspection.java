package org.ontograph.workbench;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.quality.DataQuality.Target;
import org.ontograph.quality.DataQuality;

/**
 * 草稿诊断仅检查冻结模型；样例子图可以独立于其他尚未填完的标签验证。
 */
public final class DraftInspection {
    private DraftInspection() {
    }

    public record Issue(String path, String code, String message) {
    }

    public record Property(String name, String column, String expectedType, String actualType, String status) {
    }

    public record Element(Target target, String label, String path, String structure, String mapping,
                          List<Property> properties, List<Issue> issues) {
        public Element {
            properties = List.copyOf(properties);
            issues = List.copyOf(issues);
        }
    }

    public record Report(boolean valid, String checkedAt, long elapsedMs, List<Issue> issues, List<Element> elements) {
        public Report {
            issues = List.copyOf(issues);
            elements = List.copyOf(elements);
        }
    }

    public record QualityReport(String checkedAt, DataQuality.Options options, DataQuality.Report report) {
    }

    public static Schema qualitySchema(Schema schema, DataQuality.Options options) {
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        var identities = new LinkedHashMap<String, String>();
        for (var target : Target.values()) {
            var selected = target == Target.VERTEX ? options.vertices() : options.edges();
            var labels = selected == null ? (target == Target.VERTEX ? schema.vertices() : schema.edges()).keySet() : selected;
            for (String label : labels) {
                var scope = select(schema, target, label);
                vertices.putAll(scope.vertices());
                edges.putAll(scope.edges());
                identities.putAll(scope.identityLabels());
            }
        }
        return new Schema(vertices, edges, identities);
    }

    /**
     * 只保留选定元素、边的两端及共享身份依赖，不改写源 Schema。
     */
    public static Schema select(Schema schema, Target target, String label) {
        if (target == null) throw new IllegalArgumentException("必须选择 VERTEX 或 EDGE");
        Schema.ident(label);
        var vertices = new LinkedHashMap<String, Schema.Mapping>();
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        var needed = new LinkedHashSet<String>();
        if (target == Target.VERTEX) needed.add(label);
        else {
            var edge = schema.edges().get(label);
            if (edge == null) throw new IllegalArgumentException("找不到草稿边标签 " + label);
            edges.put(label, edge);
            needed.add(edge.from());
            needed.add(edge.to());
        }
        var identities = new LinkedHashMap<String, String>();
        var pending = new ArrayList<>(needed);
        for (int position = 0; position < pending.size(); position++) {
            String name = pending.get(position);
            var mapping = schema.vertices().get(name);
            if (mapping == null) throw new IllegalArgumentException("草稿缺少有效顶点标签 " + name);
            vertices.put(name, mapping);
            if (schema.identityLabels().containsKey(name)) {
                String parent = schema.identityLabels().get(name);
                identities.put(name, parent);
                if (needed.add(parent)) pending.add(parent);
            }
        }
        return Schema.validate(new Schema(vertices, edges, identities));
    }

    /**
     * 每个元素分别报告结构、物理映射和全部属性期望类型；相同物理表本次只读一次。
     */
    public static Report inspect(Schema schema, WorkbenchDocuments.Editor editor, Connection db,
                                 long deadline, QueryCancellation cancellation) throws SQLException {
        return inspect(schema, editor, db, deadline, cancellation, new HashMap<>());
    }

    public static Report inspect(Schema schema, WorkbenchDocuments.Editor editor, Connection db,
                                 long deadline, QueryCancellation cancellation, Map<String, Map<String, String>> columns) throws SQLException {
        long started = System.nanoTime();
        var roots = new ArrayList<Issue>();
        var elements = new ArrayList<Element>();
        var budget = new Query.ResultBudget();
        try {
            Schema.validate(schema);
        } catch (IllegalArgumentException error) {
            roots.add(new Issue("schema", "INVALID_STRUCTURE", error.getMessage()));
        }
        for (var target : Target.values()) {
            var mappings = target == Target.VERTEX ? schema.vertices() : schema.edges();
            for (String label : mappings.keySet()) {
                cancellation.check();
                String path = path(target, label);
                var issues = new ArrayList<Issue>();
                var properties = new ArrayList<Property>();
                String structure = "PASSED", physical = "SKIPPED";
                Schema selected = null;
                try {
                    selected = select(schema, target, label);
                } catch (IllegalArgumentException error) {
                    structure = "FAILED";
                    issues.add(new Issue(path, "INVALID_STRUCTURE", error.getMessage()));
                }
                if (selected != null && db != null) {
                    try {
                        MappingStore.validateColumns(selected, db, columns, deadline, cancellation);
                        physical = "PASSED";
                        properties.addAll(properties(schema, editor, target, label, columns));
                        for (var property : properties)
                            if (property.status.equals("MISMATCH"))
                                issues.add(new Issue(path + ".properties." + property.name, "PROPERTY_TYPE_MISMATCH",
                                        property.name + " 期望 " + property.expectedType + "，Doris 列 " + property.column + " 为 " + property.actualType));
                    } catch (IllegalArgumentException error) {
                        physical = "FAILED";
                        issues.add(new Issue(path, "INVALID_DORIS_MAPPING", error.getMessage()));
                    }
                }
                budget.addRow(List.of(target.name(), label, structure, physical));
                for (var issue : issues) budget.addRow(List.of(issue.path, issue.code, issue.message));
                for (var property : properties)
                    budget.addRow(List.of(property.name, property.column, property.expectedType, property.actualType, property.status));
                elements.add(new Element(target, label, path, structure, physical, properties, issues));
            }
        }
        for (var issue : roots) budget.addRow(List.of(issue.path, issue.code, issue.message));
        boolean valid = roots.isEmpty() && elements.stream().allMatch(value -> value.structure.equals("PASSED") && value.mapping.equals("PASSED") && value.issues.isEmpty());
        return new Report(valid, Instant.now().toString(), TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - started)), roots, elements);
    }

    public static void requireValid(Report report) {
        if (!report.valid) {
            if (!report.issues.isEmpty()) throw new IllegalArgumentException(report.issues.getFirst().message);
            throw new IllegalArgumentException(report.elements.stream().flatMap(value -> value.issues.stream()).findFirst().map(Issue::message).orElse("草稿尚未通过校验"));
        }
    }

    /**
     * 发布持锁校验所用的列定义直接检查期望类型，避免额外一次元数据查询。
     */
    public static void requireExpectedTypes(Schema schema, WorkbenchDocuments.Editor editor, Map<String, Map<String, String>> columns) {
        for (var target : Target.values())
            for (String label : (target == Target.VERTEX ? schema.vertices() : schema.edges()).keySet())
                for (var property : properties(schema, editor, target, label, columns))
                    if (property.status.equals("MISMATCH"))
                        throw new IllegalArgumentException(path(target, label) + ".properties." + property.name + " 期望 " + property.expectedType + "，Doris 为 " + property.actualType);
    }

    private static List<Property> properties(Schema schema, WorkbenchDocuments.Editor editor, Target target, String label,
                                             Map<String, Map<String, String>> columns) {
        var mapping = (target == Target.VERTEX ? schema.vertices() : schema.edges()).get(label);
        var appearance = (target == Target.VERTEX ? editor.vertices() : editor.edges()).get(label);
        var declarations = appearance == null || appearance.properties() == null ? Map.<String, WorkbenchDocuments.PropertyInfo>of() : appearance.properties();
        var values = new ArrayList<Property>();
        mapping.properties().forEach((name, column) -> {
            var declaration = declarations.get(name);
            String expected = declaration == null || declaration.type() == null ? "unknown" : declaration.type();
            String actual = columns.get(mapping.source().key()).get(column);
            values.add(new Property(name, column, expected, actual, expected.equals("unknown") ? "UNDECLARED" : compatible(expected, actual) ? "MATCHED" : "MISMATCH"));
        });
        return values;
    }

    static boolean compatible(String expected, String actual) {
        String type = actual.toLowerCase(Locale.ROOT).replace(" ", "");
        return switch (expected) {
            case "unknown" -> true;
            case "string", "enum" -> type.matches("char\\(\\d+\\)|varchar\\(\\d+\\)|string|text");
            case "integer" -> type.matches("(tinyint|smallint|int|integer|bigint|largeint)(\\(\\d+\\))?");
            case "decimal" -> type.matches("decimal(v2|v3)?\\(\\d+,\\d+\\)");
            case "double" -> type.equals("float") || type.equals("double");
            case "boolean" -> type.equals("boolean") || type.equals("bool");
            case "date" -> type.equals("date") || type.equals("datev2");
            case "datetime" -> type.matches("datetime(v2)?(\\(\\d+\\))?");
            default -> false;
        };
    }

    private static String path(Target target, String label) {
        return "schema." + (target == Target.VERTEX ? "vertices." : "edges.") + label;
    }
}
