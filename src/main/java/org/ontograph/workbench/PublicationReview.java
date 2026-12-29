package org.ontograph.workbench;

import java.util.*;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;

/**
 * 冻结模型的发布差异与资产影响；报告不执行数据查询，确认不能代替提交时的元数据校验。
 */
public final class PublicationReview {
    private PublicationReview() {
    }

    public record Change(String path, String category, String operation, Object before, Object after, boolean risky) {
    }

    public record Board(String graph, String id, long revision, WorkbenchDocuments.Dashboard content) {
    }

    public record Inventory(List<QueryAssets.Revision> queries, List<Board> boards, String digest) {
    }

    public record Inspection(String key, String cypher, Map<String, Object> parameters,
                             QueryAssets.Content declaration) {
    }

    public record Assessment(QueryAssets.Validation validation, String error) {
    }

    public record Analysis(DraftInspection.Report validation, Map<String, Map<String, String>> columnTypes,
                           Map<String, Assessment> current, Map<String, Assessment> candidate) {
    }

    public record Asset(String queryId, long revision, String name, String currentStatus, String candidateStatus,
                        String reason, List<Change> changes) {
    }

    public record Card(String boardGraph, String boardId, long boardRevision, String cardId, String title,
                       String queryId, Long queryRevision, String currentStatus, String candidateStatus,
                       String reason) {
    }

    public record Report(String publicationId, String modelRevision, long draftRevision, long expectedVersion,
                         long currentVersion, String currentModelRevision,
                         String reviewedAt, String inventoryDigest, boolean complete, boolean canCommit,
                         boolean requiresAcknowledgement,
                         DraftInspection.Report validation, List<Change> changes, List<Change> externalChanges,
                         List<Asset> assets, List<Card> cards,
                         Map<String, Map<String, String>> columnTypes) {
    }

    public record Result(String digest, Report report) {
    }

    static String queryKey(String id, long revision) {
        return "query:" + id + ":" + revision;
    }

    static String cardKey(String graph, String board, String card) {
        return "card:" + graph + ":" + board + ":" + card;
    }

    static String status(QueryAssets.Revision asset, Assessment assessment) {
        if (assessment == null || assessment.validation == null) return "NEEDS_REPAIR";
        if (!asset.validation().columnTypes().equals(assessment.validation.columnTypes())) return "NEEDS_REPAIR";
        return asset.validation().bindings().equals(assessment.validation.bindings()) ? "READY" : "REVIEW_REQUIRED";
    }

    static String directStatus(Assessment before, Assessment after) {
        if (after == null || after.validation == null) return "NEEDS_REPAIR";
        if (before == null || before.validation == null) return "REVIEW_REQUIRED";
        if (!before.validation.columnTypes().equals(after.validation.columnTypes())) return "NEEDS_REPAIR";
        return before.validation.bindings().equals(after.validation.bindings()) ? "READY" : "REVIEW_REQUIRED";
    }

    static String reason(String status, Assessment value) {
        if (value != null && value.error != null) return value.error;
        return switch (status) {
            case "READY" -> "引用映射兼容，源数据仍可能变化";
            case "REVIEW_REQUIRED" -> "表、列、端点或身份绑定变化，需核对口径";
            default -> "引用、标签范围或原生列类型需要修复";
        };
    }

    static List<Change> diff(Schema before, WorkbenchDocuments.Editor oldEditor, Schema after, WorkbenchDocuments.Editor editor) {
        var result = new ArrayList<Change>();
        mappings(result, "vertices", before == null ? Map.of() : before.vertices(), after.vertices());
        mappings(result, "edges", before == null ? Map.of() : before.edges(), after.edges());
        var labels = new TreeSet<String>();
        if (before != null) labels.addAll(before.identityLabels().keySet());
        labels.addAll(after.identityLabels().keySet());
        for (String label : labels)
            add(result, "identityLabels." + label, "IDENTITY", before == null ? null : before.identityLabels().get(label), after.identityLabels().get(label), true);
        appearance(result, "vertices", oldEditor == null ? Map.of() : oldEditor.vertices(), editor == null ? Map.of() : editor.vertices());
        appearance(result, "edges", oldEditor == null ? Map.of() : oldEditor.edges(), editor == null ? Map.of() : editor.edges());
        return List.copyOf(result);
    }

    static List<Change> typeDiff(Map<String, Map<String, String>> before, Map<String, Map<String, String>> after) {
        var result = new ArrayList<Change>();
        var labels = new TreeSet<>(before.keySet());
        labels.addAll(after.keySet());
        for (String label : labels) {
            var a = before.getOrDefault(label, Map.of());
            var b = after.getOrDefault(label, Map.of());
            var fields = new TreeSet<>(a.keySet());
            fields.addAll(b.keySet());
            for (String field : fields)
                add(result, "columns." + label + "." + field, "COLUMN_TYPE", a.get(field), b.get(field), true);
        }
        return result;
    }

    private static void mappings(List<Change> result, String target, Map<String, Schema.Mapping> before, Map<String, Schema.Mapping> after) {
        var labels = new TreeSet<>(before.keySet());
        labels.addAll(after.keySet());
        for (String label : labels) {
            var left = before.get(label);
            var right = after.get(label);
            String path = "schema." + target + "." + label;
            if (left == null || right == null) {
                add(result, path, "LABEL", left, right, left != null);
                continue;
            }
            add(result, path + ".catalog", "MAPPING", left.catalog(), right.catalog(), true);
            add(result, path + ".database", "MAPPING", left.database(), right.database(), true);
            add(result, path + ".table", "MAPPING", left.table(), right.table(), true);
            add(result, path + ".idColumns", "IDENTITY", left.ids(), right.ids(), true);
            add(result, path + ".from", "ENDPOINT", left.from(), right.from(), true);
            add(result, path + ".to", "ENDPOINT", left.to(), right.to(), true);
            add(result, path + ".srcColumns", "ENDPOINT", left.sources(), right.sources(), true);
            add(result, path + ".dstColumns", "ENDPOINT", left.targets(), right.targets(), true);
            var properties = new TreeSet<>(left.properties().keySet());
            properties.addAll(right.properties().keySet());
            for (String name : properties)
                add(result, path + ".properties." + name, "PROPERTY", left.properties().get(name), right.properties().get(name), left.properties().containsKey(name));
        }
    }

    private static void appearance(List<Change> result, String target, Map<String, WorkbenchDocuments.Appearance> before, Map<String, WorkbenchDocuments.Appearance> after) {
        var labels = new TreeSet<>(before.keySet());
        labels.addAll(after.keySet());
        for (String label : labels) {
            var left = before.get(label);
            var right = after.get(label);
            String path = "editor." + target + "." + label;
            add(result, path + ".displayName", "PRESENTATION", left == null ? null : left.displayName(), right == null ? null : right.displayName(), false);
            add(result, path + ".description", "PRESENTATION", left == null ? null : left.description(), right == null ? null : right.description(), false);
            add(result, path + ".color", "PRESENTATION", left == null ? null : left.color(), right == null ? null : right.color(), false);
            add(result, path + ".x", "PRESENTATION", left == null ? null : left.x(), right == null ? null : right.x(), false);
            add(result, path + ".y", "PRESENTATION", left == null ? null : left.y(), right == null ? null : right.y(), false);
            add(result, path + ".cardinality", "PRESENTATION", left == null ? null : left.cardinality(), right == null ? null : right.cardinality(), false);
            add(result, path + ".displayProperty", "PRESENTATION", left == null ? null : left.displayProperty(), right == null ? null : right.displayProperty(), false);
            var lp = left == null || left.properties() == null ? Map.<String, WorkbenchDocuments.PropertyInfo>of() : left.properties();
            var rp = right == null || right.properties() == null ? Map.<String, WorkbenchDocuments.PropertyInfo>of() : right.properties();
            var properties = new TreeSet<>(lp.keySet());
            properties.addAll(rp.keySet());
            for (String name : properties) {
                var a = lp.get(name);
                var b = rp.get(name);
                String p = path + ".properties." + name;
                add(result, p + ".type", "EXPECTED_TYPE", a == null || a.type() == null ? "unknown" : a.type(), b == null || b.type() == null ? "unknown" : b.type(), true);
                add(result, p + ".description", "PRESENTATION", a == null ? null : a.description(), b == null ? null : b.description(), false);
                add(result, p + ".unit", "PRESENTATION", a == null ? null : a.unit(), b == null ? null : b.unit(), false);
                add(result, p + ".displayName", "PRESENTATION", a == null ? null : a.displayName(), b == null ? null : b.displayName(), false);
                add(result, p + ".enumValues", "DECLARED_ENUM", a == null ? null : a.enumValues(), b == null ? null : b.enumValues(), false);
            }
        }
    }

    /**
     * 稳定UUID的改名/关系/声明仍进入报告；逻辑变更不能只比较最终可执行映射。
     */
    static List<Change> logicalDiff(LogicalModel before, LogicalModel after) {
        var result = new ArrayList<Change>();
        for (boolean edge : List.of(false, true)) {
            var left = before == null ? Map.<String, LogicalModel.Element>of() : edge ? before.edges() : before.vertices();
            var right = after == null ? Map.<String, LogicalModel.Element>of() : edge ? after.edges() : after.vertices();
            var ids = new TreeSet<>(left.keySet());
            ids.addAll(right.keySet());
            for (String id : ids) {
                var a = left.get(id);
                var b = right.get(id);
                String path = "logical." + (edge ? "edges." : "vertices.") + id;
                add(result, path + ".details", "LOGICAL_MODEL", a == null ? null : a.details(), b == null ? null : b.details(), a != null && b == null);
                add(result, path + ".catalog", "LOGICAL_BINDING", a == null ? null : a.catalog(), b == null ? null : b.catalog(), true);
                add(result, path + ".database", "LOGICAL_BINDING", a == null ? null : a.database(), b == null ? null : b.database(), true);
                add(result, path + ".table", "LOGICAL_BINDING", a == null ? null : a.table(), b == null ? null : b.table(), false);
                add(result, path + ".idColumns", "LOGICAL_BINDING", a == null ? null : a.idColumns(), b == null ? null : b.idColumns(), false);
                add(result, path + ".selectedKey", "LOGICAL_MODEL", a == null ? null : a.selectedKey(), b == null ? null : b.selectedKey(), false);
                add(result, path + ".identityParent", "LOGICAL_MODEL", a == null ? null : a.identityParent(), b == null ? null : b.identityParent(), false);
                add(result, path + ".inherits", "INHERITANCE_NOTE", a == null ? null : a.inherits(), b == null ? null : b.inherits(), false);
                add(result, path + ".from", "LOGICAL_MODEL", a == null ? null : a.from(), b == null ? null : b.from(), false);
                add(result, path + ".to", "LOGICAL_MODEL", a == null ? null : a.to(), b == null ? null : b.to(), false);
                add(result, path + ".sourceColumns", "LOGICAL_BINDING", a == null ? null : a.sourceColumns(), b == null ? null : b.sourceColumns(), false);
                add(result, path + ".targetColumns", "LOGICAL_BINDING", a == null ? null : a.targetColumns(), b == null ? null : b.targetColumns(), false);
                add(result, path + ".cardinality", "LOGICAL_MODEL", a == null ? null : a.cardinality(), b == null ? null : b.cardinality(), false);
                var properties = new TreeSet<String>();
                if (a != null) properties.addAll(a.properties().keySet());
                if (b != null) properties.addAll(b.properties().keySet());
                for (String property : properties)
                    add(result, path + ".properties." + property, "LOGICAL_PROPERTY", a == null ? null : a.properties().get(property), b == null ? null : b.properties().get(property), false);
                var keys = new TreeSet<String>();
                if (a != null) keys.addAll(a.candidateKeys().keySet());
                if (b != null) keys.addAll(b.candidateKeys().keySet());
                for (String key : keys)
                    add(result, path + ".candidateKeys." + key, "CANDIDATE_KEY", a == null ? null : a.candidateKeys().get(key), b == null ? null : b.candidateKeys().get(key), false);
            }
        }
        var budget = new Query.ResultBudget();
        for (var item : result)
            budget.addRow(List.of(item.path(), Objects.toString(item.before(), ""), Objects.toString(item.after(), "")));
        return result;
    }

    private static void add(List<Change> result, String path, String category, Object before, Object after, boolean risky) {
        if (!Objects.equals(before, after))
            result.add(new Change(path, category, before == null ? "ADD" : after == null ? "REMOVE" : "CHANGE", before, after, risky));
    }
}
