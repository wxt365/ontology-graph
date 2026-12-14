package org.ontograph.planner;

import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler.Plan;

import static org.ontograph.metadata.Schema.ident;
import static org.ontograph.planner.DorisScanSql.*;

/**
 * 将已绑定的模式和已校验的投影装配为 Doris SQL，不解析 Cypher 或执行 JDBC。
 * 固定路径直接联接源表；Frontier 关联原生候选键，量词仍委派列表计划组件。
 */
final class DorisQuerySql {
    /**
     * 仅保留 SQL 联接所需的位置；不将语法树带入渲染阶段。
     */
    record Pattern(int nodeStart, int segmentStart, int edgeCount) {
    }

    // 输入仅在同步装配中借用，Scan 必须保留原对象，不能复制或跨请求缓存。
    record Match(boolean frontier, List<Pattern> patterns, List<Scan> nodes, List<Scan> edges,
                 List<Direction> directions, List<Boolean> variableEdges) {
    }

    record Selection(boolean distinct, boolean aggregated, List<String> projection, List<String> groups,
                     List<String> order, List<String> filters, List<Object> parameters, ResultShape shape,
                     int limit, Long skip) {
    }

    record Rendered(Plan plan, String matchTable, List<VariablePath.ListRule> listRules) {
    }

    // Scan 的投影会在登记原生列时变化，关联缓存必须使用对象身份，且只属于本次渲染。
    private final Map<Scan, Map<String, List<String>>> traversalNodeKeys = new IdentityHashMap<>();

    private DorisQuerySql() {
    }

    static Rendered render(Schema schema, Match match, Selection selection, ListPredicatePlanner listPredicates) {
        return new DorisQuerySql().assemble(schema, match, selection, listPredicates);
    }

    private Rendered assemble(Schema schema, Match match, Selection selection, ListPredicatePlanner listPredicates) {
        var patterns = match.patterns;
        var nodes = match.nodes;
        var edges = match.edges;
        var directions = match.directions;
        boolean variable = match.frontier;
        var projection = selection.projection;
        var groups = selection.groups;
        var order = selection.order;
        var filters = selection.filters;
        var parameters = selection.parameters;
        boolean aggregated = selection.aggregated;
        int limit = selection.limit;
        long skip = selection.skip == null ? 0 : selection.skip;
        var nodeJoins = new ArrayList<String>();
        if (variable) for (int i = 0; i < nodes.size(); i++) nodeJoins.add(traversalNodeJoin(nodes.get(i), i));
        var sql = new StringBuilder(selection.distinct ? "SELECT DISTINCT " : "SELECT ").append(String.join(", ", projection));
        int relationOffset = sql.length();
        String matchTable = "__ontograph_matches";
        var mappedTables = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        schema.vertices().values().forEach(mapping -> mappedTables.add(mapping.table()));
        schema.edges().values().forEach(mapping -> mappedTables.add(mapping.table()));
        while (mappedTables.contains(matchTable)) matchTable += "_";
        if (variable) {
            sql.append(" FROM ").append(nodes.get(0).source(schema, Direction.OUT));
            sql.append(" JOIN ").append(ident(matchTable)).append(" m ON (").append(nodeJoins.getFirst()).append(")");
            for (int i = 1; i < nodes.size(); i++)
                sql.append(" JOIN ").append(nodes.get(i).source(schema, Direction.OUT))
                        .append(" ON (").append(nodeJoins.get(i)).append(")");
            for (int i = 0; i < edges.size(); i++)
                if (!match.variableEdges.get(i)) {
                    var edge = edges.get(i);
                    var keys = new ArrayList<String>();
                    int type = 0;
                    for (var entry : edge.types().entrySet()) {
                        // 每种边类型使用独立原生键列，避免异构 ID 经 UNION 公共类型后丢失精度。
                        var mapping = entry.getValue();
                        var field = nativeKeys(edge, entry.getKey(), mapping.ids());
                        var source = nativeKeys(edge, entry.getKey(), mapping.sources());
                        var target = nativeKeys(edge, entry.getKey(), mapping.targets());
                        var orientations = new ArrayList<String>();
                        if (directions.get(i) != Direction.IN)
                            orientations.add("((" + traversalEndpoint(schema, nodes.get(segmentNode(patterns, i)), mapping.from(), source) + ") AND ("
                                    + traversalEndpoint(schema, nodes.get(segmentNode(patterns, i) + 1), mapping.to(), target) + "))");
                        if (directions.get(i) != Direction.OUT)
                            orientations.add("((" + traversalEndpoint(schema, nodes.get(segmentNode(patterns, i)), mapping.to(), target) + ") AND ("
                                    + traversalEndpoint(schema, nodes.get(segmentNode(patterns, i) + 1), mapping.from(), source) + "))");
                        if (!orientations.isEmpty())
                            keys.add("(" + edge.alias() + ".kind = '" + entry.getKey() + "' AND "
                                    + KeySql.equal(field, keyFields("m", "edge_" + i + "_" + type, field.size())) + " AND (" + String.join(" OR ", orientations) + "))");
                        type++;
                    }
                    sql.append(" JOIN ").append(edge.source(schema, Direction.OUT))
                            .append(" ON (").append(keys.isEmpty() ? "1=0" : String.join(" OR ", keys)).append(")");
                }
        } else {
            // 先登记所有原生端点列，再生成扫描分支；各模式之间以 CROSS JOIN 加共享身份条件连接。
            var joins = new ArrayList<String>();
            for (int i = 0; i < edges.size(); i++) {
                int node = segmentNode(patterns, i);
                joins.add(typedEndpoint(schema, nodes.get(node), edges.get(i), directions.get(i), true));
                joins.add(typedEndpoint(schema, nodes.get(node + 1), edges.get(i), directions.get(i), false));
            }
            for (int p = 0; p < patterns.size(); p++) {
                var pattern = patterns.get(p);
                sql.append(p == 0 ? " FROM " : " CROSS JOIN ").append(nodes.get(pattern.nodeStart).source(schema, Direction.OUT));
                for (int local = 0; local < pattern.edgeCount; local++) {
                    int edge = pattern.segmentStart + local;
                    sql.append(" JOIN ").append(edges.get(edge).source(schema, directions.get(edge))).append(" ON (").append(joins.get(2 * edge)).append(")")
                            .append(" JOIN ").append(nodes.get(pattern.nodeStart + local + 1).source(schema, Direction.OUT))
                            .append(" ON (").append(joins.get(2 * edge + 1)).append(")");
                }
            }
        }
        var listRules = listPredicates.render(schema, sql.substring(relationOffset), sql, matchTable, mappedTables);
        if (!filters.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", filters));
        if (aggregated && !groups.isEmpty()) sql.append(" GROUP BY ").append(String.join(", ", groups));
        if (!order.isEmpty()) sql.append(" ORDER BY ").append(String.join(", ", order));
        sql.append(" LIMIT ").append(limit);
        if (selection.skip != null) sql.append(" OFFSET ").append(skip);
        var resultPlan = new Plan(sql.toString(), List.copyOf(parameters), selection.shape);
        return new Rendered(resultPlan, matchTable, listRules);
    }

    private static int segmentNode(List<Pattern> patterns, int segment) {
        for (var pattern : patterns)
            if (segment >= pattern.segmentStart && segment < pattern.segmentStart + pattern.edgeCount)
                return pattern.nodeStart + segment - pattern.segmentStart;
        throw new IllegalStateException("关系段不属于任何模式");
    }

    /**
     * 在类型分列的原生键上关联候选，gid 的 UNION 公共类型不参与身份比较。
     */
    private String traversalNodeJoin(Scan scan, int position) {
        var keys = new LinkedHashMap<String, List<String>>();
        var conditions = new ArrayList<String>();
        int type = 0;
        for (var entry : scan.types().entrySet()) {
            var field = nativeKeys(scan, entry.getKey(), entry.getValue().ids());
            keys.put(entry.getKey(), field);
            conditions.add("(" + scan.alias() + ".mapped_label = '" + entry.getKey() + "' AND "
                    + KeySql.equal(field, keyFields("m", "node_" + position + "_" + type++, field.size())) + ")");
        }
        traversalNodeKeys.put(scan, keys);
        return String.join(" OR ", conditions);
    }

    private String traversalEndpoint(Schema schema, Scan scan, String label, List<String> edgeKey) {
        var conditions = new ArrayList<String>();
        traversalNodeKeys.get(scan).forEach((candidate, field) -> {
            if (schema.identityLabel(candidate).equals(schema.identityLabel(label)))
                conditions.add("(" + scan.alias() + ".mapped_label = '" + candidate + "' AND " + KeySql.equal(field, edgeKey) + ")");
        });
        return conditions.isEmpty() ? "1=0" : String.join(" OR ", conditions);
    }
}
