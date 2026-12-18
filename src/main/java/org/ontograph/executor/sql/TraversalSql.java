package org.ontograph.executor.sql;

import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/**
 * Doris 邻接计划。路径枚举保留所有边，BFS 按目标收敛为一条真实前驱边。
 */
public final class TraversalSql {
    /** 距离阶段保留来源键用于校验，但不读取无需回填的边标识。 */
    private enum Projection {EDGES, PREDECESSORS, DISTANCE}

    private TraversalSql() {
    }

    public static List<VariablePath.Expansion> expansions(Schema schema, VariablePath.Segment segment, String kind) {
        var result = new ArrayList<VariablePath.Expansion>();
        for (var relation : segment.relations()) {
            if (!relation.eligible()) continue;
            var edge = schema.edges().get(relation.label());
            String from = schema.identityLabel(edge.from()), to = schema.identityLabel(edge.to());
            if (!segment.direction().equals("IN") && from.equals(kind))
                result.add(new VariablePath.Expansion(edge.from(), edge.to(), relation, false, false));
            if (!segment.direction().equals("OUT") && to.equals(kind))
                result.add(new VariablePath.Expansion(edge.to(), edge.from(), relation, true, segment.direction().equals("BOTH") && from.equals(to)));
        }
        return result;
    }

    public static Compiler.Plan neighbors(Schema schema, VariablePath.Expansion expansion, List<Object> batch,
                                          int maximum, boolean shortest) {
        return neighbors(schema, expansion, batch, maximum,
                shortest ? Projection.PREDECESSORS : Projection.EDGES);
    }

    public static Compiler.Plan distanceNeighbors(Schema schema, VariablePath.Expansion expansion,
            List<Object> batch, int maximum) {
        return neighbors(schema, expansion, batch, maximum, Projection.DISTANCE);
    }

    private static Compiler.Plan neighbors(Schema schema, VariablePath.Expansion expansion, List<Object> batch,
            int maximum, Projection projection) {
        boolean shortest = projection != Projection.EDGES;
        boolean includeEdge = projection != Projection.DISTANCE;
        var source = schema.vertices().get(expansion.from());
        var vertex = schema.vertices().get(expansion.to());
        var edge = schema.edges().get(expansion.relation().label());
        var from = KeySql.columns("e", expansion.reverse() ? edge.targets() : edge.sources());
        var to = KeySql.columns("e", expansion.reverse() ? edge.sources() : edge.targets());
        var target = KeySql.columns("v", vertex.ids());
        var edgeId = KeySql.columns("e", edge.ids());
        var parameters = new ArrayList<Object>();
        var columns = new ArrayList<String>();
        if (shortest) {
            if (from.size() == 1 && (!includeEdge || edgeId.size() == 1)) {
                // 单源键用MIN选真实前驱；只有路径恢复还需要同时选择属于该前驱的边。
                columns.add("MIN(" + from.getFirst() + ") AS source_id");
                columns.addAll(KeySql.projections(target, "target_id"));
                if (includeEdge)
                    columns.add("MIN_BY(" + edgeId.getFirst() + "," + from.getFirst() + ") AS edge_id");
            } else {
                // 选择器含完整源键，路径恢复时再加入边键，避免独立MIN拼出不存在的元组。
                var selectorParts = new ArrayList<>(from);
                if (includeEdge) selectorParts.addAll(edgeId);
                String selector = KeySql.encode(selectorParts);
                columns.addAll(selected(from, selector, "source_id"));
                columns.addAll(KeySql.projections(target, "target_id"));
                if (includeEdge) columns.addAll(selected(edgeId, selector, "edge_id"));
            }
        } else {
            columns.addAll(KeySql.projections(from, "source_id"));
            columns.addAll(KeySql.projections(target, "target_id"));
            columns.addAll(KeySql.projections(edgeId, "edge_id"));
        }
        var sql = new StringBuilder(shortest ? "SELECT " : "SELECT DISTINCT ").append(String.join(",", columns))
                .append(" FROM ").append(ident(edge.table())).append(" e JOIN ").append(ident(source.table())).append(" s ON ")
                .append(KeySql.equal(KeySql.columns("s", source.ids()), from)).append(" JOIN ").append(ident(vertex.table()))
                .append(" v ON ").append(KeySql.equal(target, to)).append(" WHERE ");
        try {
            sql.append(KeySql.in(from, batch, parameters));
        } catch (java.sql.SQLException error) {
            throw new IllegalArgumentException("邻接计划键与映射不一致", error);
        }
        sql.append(" AND ").append(KeySql.present(edgeId));
        if (expansion.omitLoops()) sql.append(" AND ").append(KeySql.different(from, to));
        for (var filter : expansion.relation().filters()) {
            sql.append(" AND e.").append(ident(filter.column())).append(" = ?");
            parameters.add(filter.value());
        }
        if (shortest) sql.append(" GROUP BY ").append(String.join(",", target));
        sql.append(" LIMIT ").append(maximum + 1);
        var shape = includeEdge ? new ResultShape(List.of(
                new ResultShape.Key(from.size()), new ResultShape.Key(target.size()), new ResultShape.Key(edgeId.size())))
                : new ResultShape(List.of(new ResultShape.Key(from.size()), new ResultShape.Key(target.size())));
        return new Compiler.Plan(sql.toString(), List.copyOf(parameters), shape);
    }

    private static List<String> selected(List<String> columns, String selector, String base) {
        return KeySql.projections(columns.stream().map(column -> "MIN_BY(" + column + "," + selector + ")").toList(), base);
    }
}
