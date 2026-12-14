package org.ontograph.planner;

import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler.Plan;

import static org.ontograph.metadata.Schema.ident;
import static org.ontograph.planner.Compiler.pathField;
import static org.ontograph.planner.DorisScanSql.*;

/**
 * 单次编译的列表来源与量词计划。成员关系按来源共享，量词真值仍由 Doris 汇总。
 * 不解析谓词、不执行 JDBC；局部名称的进入/退出与递归编译由 Compiler 负责。
 */
final class ListPredicatePlanner {
    record ListBinding(VariablePath.ListSource source, Map<String, Schema.Mapping> types) {
    }

    private record QuantifiedRule(String quantifier, VariablePath.ListSource source, Scan local, String test,
                                  List<Object> parameters) {
    }

    private final Map<String, ListBinding> sources = new LinkedHashMap<>();
    private final List<QuantifiedRule> quantifiedRules = new ArrayList<>();

    void register(String name, VariablePath.ListSource source, Map<String, Schema.Mapping> types) {
        sources.put(name, new ListBinding(source, types));
    }

    ListBinding source(String name) {
        return sources.get(name);
    }

    int size() {
        return quantifiedRules.size();
    }

    /**
     * 参数已从最终 WHERE 的绑定序列移出，但仍计入整个输入的总预算。
     */
    void add(String quantifier, VariablePath.ListSource source, Scan local, String test, List<Object> parameters) {
        quantifiedRules.add(new QuantifiedRule(quantifier, source, local, test, parameters));
    }

    int parameterCount() {
        return quantifiedRules.stream().mapToInt(rule -> rule.parameters.size()).sum();
    }

    /**
     * 保留原扫描实例与量词顺序，供绑定组件收集实际属性依赖。
     */
    List<Scan> localScans() {
        return quantifiedRules.stream().map(rule -> rule.local).toList();
    }

    /**
     * 每个候选只生成一行量词结果。先由 Doris 计算各成员的三值真值，再按候选汇总。
     */
    List<VariablePath.ListRule> render(Schema schema, String relation, StringBuilder sql,
                                       String matchTable, Set<String> mappedTables) {
        var taken = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        taken.addAll(mappedTables);
        taken.add(matchTable);
        var members = new LinkedHashMap<VariablePath.ListSource, String>();
        var result = new ArrayList<VariablePath.ListRule>();
        for (int index = 0; index < quantifiedRules.size(); index++) {
            var rule = quantifiedRules.get(index);
            if (rule.local.types().values().stream().mapToInt(mapping -> mapping.ids().size()).sum() + 2 > 2048)
                throw new IllegalArgumentException("列表成员最多 2048 列，请缩小标签范围");
            String membership = members.computeIfAbsent(rule.source, source -> uniqueTable(matchTable + "_list_" + members.size(), taken));
            String table = uniqueTable(matchTable + "_rule_" + index, taken);
            String item = "i" + index;
            // 原生键登记必须先于 source 渲染，避免扫描分支遗漏成员关联列。
            var keys = new ArrayList<String>();
            int type = 0;
            for (var entry : rule.local.types().entrySet()) {
                var key = nativeKeys(rule.local, entry.getKey(), entry.getValue().ids());
                keys.add("(" + rule.local.alias() + ".mapped_label='" + entry.getKey() + "' AND "
                        + KeySql.equal(key, keyFields(item, "key_" + type++, key.size())) + ")");
            }
            String token = rule.source.kind() == VariablePath.ValueKind.PATH ? pathField("path_id", rule.source.index()) : "trail_" + rule.source.index();
            String values = "SELECT m.match_id," + item + ".ordinal,CAST((" + rule.test + ") AS BOOLEAN) AS truth" + relation
                    + " LEFT JOIN " + ident(membership) + " " + item + " ON " + item + ".list_id=m." + token
                    + " LEFT JOIN " + rule.local.source(schema, Direction.OUT) + " ON (" + (keys.isEmpty() ? "1=0" : String.join(" OR ", keys)) + ")";
            String query = "SELECT match_id," + quantifiedValue(rule.quantifier) + " AS value FROM (" + values + ") truth_rows GROUP BY match_id";
            result.add(new VariablePath.ListRule(membership, table, rule.source, new Plan(query, rule.parameters)));
            sql.append(" LEFT JOIN ").append(ident(table)).append(" q").append(index).append(" ON q").append(index).append(".match_id=m.match_id");
        }
        return List.copyOf(result);
    }

    // Doris 表名按大小写不敏感避让，包含映射表与本次生成的成员/规则表。
    private static String uniqueTable(String base, Set<String> taken) {
        while (!taken.add(base)) base += "_";
        return base;
    }

    // LEFT JOIN 为零成员保留 ordinal=NULL 行；不能将其当作未知成员计数。
    private static String quantifiedValue(String quantifier) {
        String yes = "SUM(CASE WHEN ordinal IS NOT NULL AND truth THEN 1 ELSE 0 END)";
        String no = "SUM(CASE WHEN ordinal IS NOT NULL AND NOT truth THEN 1 ELSE 0 END)";
        String unknown = "SUM(CASE WHEN ordinal IS NOT NULL AND truth IS NULL THEN 1 ELSE 0 END)";
        return switch (quantifier) {
            case "ALL" -> "CASE WHEN " + no + ">0 THEN FALSE WHEN " + unknown + ">0 THEN NULL ELSE TRUE END";
            case "ANY" -> "CASE WHEN " + yes + ">0 THEN TRUE WHEN " + unknown + ">0 THEN NULL ELSE FALSE END";
            case "NONE" -> "CASE WHEN " + yes + ">0 THEN FALSE WHEN " + unknown + ">0 THEN NULL ELSE TRUE END";
            case "SINGLE" ->
                    "CASE WHEN " + yes + ">1 THEN FALSE WHEN " + unknown + ">0 THEN NULL WHEN " + yes + "=1 THEN TRUE ELSE FALSE END";
            default -> throw new IllegalArgumentException("未知列表量词");
        };
    }
}
