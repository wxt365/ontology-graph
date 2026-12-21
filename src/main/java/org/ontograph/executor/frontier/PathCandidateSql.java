package org.ontograph.executor.frontier;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.frontier.VariablePath.*;
import org.ontograph.executor.sql.Query;
import org.ontograph.model.GraphValue;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.model.GraphKey;
import org.ontograph.planner.Compiler;

import static org.ontograph.executor.frontier.VariablePath.limit;
import static org.ontograph.metadata.Schema.ident;

/** 所有模式共用一份最终绑定与单元格预算，保留路径索引供投影后回填。 */
record PathCandidateSql(VariablePath plan, VariablePath.Request request) {
    record Candidates(Compiler.Plan query, List<Trail> paths, List<Trail> trails) {}

    private record PathKey(List<Key> vertices, List<Key> edges) {
    }

    private record PatternPathKey(int pattern, PathKey path) {
    }

    Candidates build(List<Match> matches) throws SQLException {
        var pathIds = new HashMap<PatternPathKey, Integer>();
        var paths = new ArrayList<Trail>();
        var trailIds = new HashMap<List<Key>, Integer>();
        var edgeTokens = new HashMap<Key, Integer>();
        var nodeTokens = new HashMap<Key, Integer>();
        var trails = new ArrayList<Trail>();
        var budget = new FinalBudget((long) plan.result().parameters().size()
                + plan.listRules().stream().mapToLong(rule -> rule.evaluation().parameters().size()).sum());
        var parameters = budget.parameters;
        var relation = new FinalRelation(budget);
        for (var match : matches) {
            request.check();
            var fields = new ArrayList<String>();
            if (!plan.listRules().isEmpty()) fields.add(relation.size() + " AS match_id");
            for (int p = 0; p < plan.patterns().size(); p++) {
                var tail = match.boundaries().get(plan.patterns().get(p).lastNode());
                // 同一模式按真实路径去重；跨模式保留各自标签投影，避免子标签路径被主标签覆盖。
                var path = new Trail(tail, root(tail));
                var key = new PatternPathKey(p, pathKey(tail));
                Integer pathId = pathIds.get(key);
                if (pathId == null) {
                    pathId = paths.size();
                    pathIds.put(key, pathId);
                    paths.add(path);
                }
                fields.add(pathId + " AS " + Compiler.pathField("path_id", p));
                fields.add(tail.depth() + " AS " + Compiler.pathField("hops", p));
            }
            for (int i = 0; i < match.boundaries().size(); i++) {
                var vertex = match.boundaries().get(i).vertex();
                String kind = plan.schema().identityLabel(vertex.label());
                var key = new Key(kind, GraphValue.sourceId(vertex.id()));
                int token = nodeTokens.computeIfAbsent(key, value -> nodeTokens.size());
                fields.add(token + " AS node_token_" + i);
                int selected = 0;
                var types = plan.nodeTypes().get(i);
                // 每条候选只绑定所属身份标签的原生键；其他类型列为空，不能用统一字符串键代替。
                for (int type = 0; type < types.size(); type++) {
                    boolean matchesType = plan.schema().identityLabel(types.get(type)).equals(kind);
                    appendKey(fields, parameters, "node_" + i + "_" + type,
                            plan.schema().vertices().get(types.get(type)).ids().size(), matchesType, vertex.id());
                    if (matchesType) selected++;
                }
                if (selected != 1) throw new SQLException("候选路径的边界标签与映射不一致");
            }
            for (int i = 0; i < plan.segments().size(); i++) {
                int left = plan.segmentNode(i);
                var end = match.boundaries().get(left + 1);
                if (plan.segments().get(i).variable()) {
                    var trail = new Trail(end, match.boundaries().get(left));
                    var key = trail.key();
                    Integer trailId = trailIds.get(key);
                    if (trailId == null) {
                        trailId = trails.size();
                        trailIds.put(key, trailId);
                        trails.add(trail);
                    }
                    fields.add(trailId + " AS trail_" + i);
                } else {
                    var edge = end.edge();
                    int token = edgeTokens.computeIfAbsent(edge.key(), key -> edgeTokens.size());
                    fields.add(token + " AS edge_token_" + i);
                    var relations = plan.segments().get(i).relations();
                    for (int type = 0; type < relations.size(); type++) {
                        boolean selected = relations.get(type).label().equals(edge.label());
                        appendKey(fields, parameters, "edge_" + i + "_" + type,
                                plan.schema().edges().get(relations.get(type).label()).ids().size(), selected, edge.id());
                    }
                }
            }
            relation.add(fields, "");
        }
        if (relation.isEmpty()) emptyMatches(relation);
        var ctes = new ArrayList<String>();
        ctes.add(ident(plan.matchTable()) + " AS (" + relation.sql() + ")");
        var membershipTables = new HashSet<String>();
        for (var rule : plan.listRules())
            if (membershipTables.add(rule.membershipTable()))
                ctes.add(ident(rule.membershipTable()) + " AS (" + membership(rule.source(), matches, pathIds, trailIds, budget) + ")");
        for (var rule : plan.listRules()) {
            ctes.add(ident(rule.resultTable()) + " AS (" + rule.evaluation().sql() + ")");
            parameters.addAll(rule.evaluation().parameters());
        }
        parameters.addAll(plan.result().parameters());
        var query = new Compiler.Plan("WITH " + String.join(",", ctes) + " " + plan.result().sql(), parameters, plan.result().shape());
        return new Candidates(query, paths, trails);
    }

    /**
     * 列表成员和候选共用绑定值/单元格预算，不能因量词增加而绕过原有护栏。
     */
    private final class FinalBudget {
        final List<Object> parameters = new ArrayList<>();
        final long reserved;
        long cells;

        FinalBudget(long reserved) {
            this.reserved = reserved;
            add(0);
        }

        void add(int width) {
            if ((long) parameters.size() + reserved > request.executionLimits.maxFinalParameters())
                throw limit("最终 SQL 绑定值", request.executionLimits.maxFinalParameters());
            // 先比较剩余预算，避免累计值溢出；候选和全部量词列表共享同一计数。
            if (width > request.executionLimits.maxFinalCells() - cells)
                throw limit("最终候选及列表单元格", request.executionLimits.maxFinalCells());
            cells += width;
        }
    }

    /** 候选/成员关系只有此处生成SELECT并计数，空结构也占用投影规模预算。 */
    private final class FinalRelation {
        private final FinalBudget budget;
        private final List<String> branches = new ArrayList<>();

        FinalRelation(FinalBudget budget) { this.budget = budget; }
        int size() { return branches.size(); }
        boolean isEmpty() { return branches.isEmpty(); }

        void add(List<String> fields, String suffix) {
            budget.add(fields.size());
            branches.add("SELECT " + String.join(",", fields) + suffix);
        }

        String sql() { return String.join(" UNION ALL ", branches); }
    }

    /**
     * 每个列表身份只展开一次，保留重复顶点的各位置，供 SINGLE 等量词按出现次数计数。
     */
    private String membership(ListSource source, List<Match> matches, Map<PatternPathKey, Integer> pathIds,
                              Map<List<Key>, Integer> trailIds, FinalBudget budget) throws SQLException {
        var relation = new FinalRelation(budget);
        var seen = new HashSet<Integer>();
        var payload = new Query.ResultBudget(request.executionLimits);
        for (var match : matches) {
            request.check();
            Trail trail;
            Integer token;
            if (source.kind() == ValueKind.PATH) {
                var tail = match.boundaries().get(plan.patterns().get(source.index()).lastNode());
                trail = new Trail(tail, root(tail));
                token = pathIds.get(new PatternPathKey(source.index(), pathKey(tail)));
            } else {
                int left = plan.segmentNode(source.index());
                trail = new Trail(match.boundaries().get(left + 1), match.boundaries().get(left));
                token = trailIds.get(trail.key());
            }
            if (token == null) throw new SQLException("列表引用了未定义的路径身份");
            if (!seen.add(token)) continue;
            for (var state = trail.tail(); ; state = state.parent()) {
                request.check();
                if (!source.vertices() && state == trail.stop()) break;
                var element = source.vertices() ? state.vertex() : state.edge();
                int selected = 0;
                int ordinal = state.depth() - trail.stop().depth() - (source.vertices() ? 0 : 1);
                var fields = new ArrayList<>(List.of(token + " AS list_id", ordinal + " AS ordinal"));
                for (int type = 0; type < source.labels().size(); type++) {
                    boolean belongs = source.labels().get(type).equals(element.label());
                    var mapping = (source.vertices() ? plan.schema().vertices() : plan.schema().edges()).get(source.labels().get(type));
                    appendKey(fields, budget.parameters, "key_" + type, mapping.ids().size(), belongs, element.id());
                    if (belongs) selected++;
                }
                if (selected != 1) throw new SQLException("列表成员标签与映射不一致");
                payload.addRow(List.of(element.label(), element.id()));
                relation.add(fields, "");
                if (state == trail.stop()) break;
            }
        }
        if (relation.isEmpty()) {
            var fields = new ArrayList<>(List.of("0 AS list_id", "0 AS ordinal"));
            for (int type = 0; type < source.labels().size(); type++) {
                var mapping = (source.vertices() ? plan.schema().vertices() : plan.schema().edges()).get(source.labels().get(type));
                appendKey(fields, budget.parameters, "key_" + type, mapping.ids().size(), false, null);
            }
            relation.add(fields, " WHERE 1=0");
        }
        return relation.sql();
    }

    /**
     * 每个类型独立占用原生分量列，计入最终绑定和单元格预算。
     */
    private void appendKey(List<String> fields, List<Object> parameters, String base, int width,
                           boolean selected, Object value) throws SQLException {
        for (int part = 0; part < width; part++)
            fields.add((selected ? "?" : "NULL") + " AS " + KeySql.field(base, part, width));
        if (selected) parameters.addAll(GraphKey.parts(value, width));
    }

    /**
     * 空输入仍提供有类型的键列，使 Doris 的空聚合返回 0/null，而非类型不明或直接丢失聚合行。
     */
    private void emptyMatches(FinalRelation relation) {
        var fields = new ArrayList<String>();
        if (!plan.listRules().isEmpty()) fields.add("0 AS match_id");
        for (int p = 0; p < plan.patterns().size(); p++) {
            fields.add("0 AS " + Compiler.pathField("path_id", p));
            fields.add("0 AS " + Compiler.pathField("hops", p));
        }
        var tables = new ArrayList<String>();
        for (int i = 0; i < plan.nodeTypes().size(); i++) {
            fields.add("0 AS node_token_" + i);
            var types = plan.nodeTypes().get(i);
            for (int type = 0; type < types.size(); type++) {
                var vertex = plan.schema().vertices().get(types.get(type));
                String alias = "n" + i + "_" + type;
                fields.addAll(KeySql.projections(KeySql.columns(alias, vertex.ids()), "node_" + i + "_" + type));
                tables.add(ident(vertex.table()) + " " + alias);
            }
        }
        for (int i = 0; i < plan.segments().size(); i++) {
            var segment = plan.segments().get(i);
            if (segment.variable()) fields.add("0 AS trail_" + i);
            else {
                fields.add("0 AS edge_token_" + i);
                for (int type = 0; type < segment.relations().size(); type++) {
                    var edge = plan.schema().edges().get(segment.relations().get(type).label());
                    String alias = "e" + i + "_" + type;
                    fields.addAll(KeySql.projections(KeySql.columns(alias, edge.ids()), "edge_" + i + "_" + type));
                    tables.add(ident(edge.table()) + " " + alias);
                }
            }
        }
        relation.add(fields, " FROM " + String.join(" CROSS JOIN ", tables) + " WHERE 1=0");
    }

    private PathKey pathKey(State tail) {
        var vertices = new ArrayList<Key>();
        var edges = new ArrayList<Key>();
        for (var state = tail; state != null; state = state.parent()) {
            vertices.add(new Key(plan.schema().identityLabel(state.vertex().label()), GraphValue.sourceId(state.vertex().id())));
            if (state.edge() != null) edges.add(state.edge().key());
        }
        return new PathKey(List.copyOf(vertices), List.copyOf(edges));
    }

    private static State root(State state) {
        while (state.parent() != null) state = state.parent();
        return state;
    }
}
