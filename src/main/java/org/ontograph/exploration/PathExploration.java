package org.ontograph.exploration;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.GraphElements;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/**
 * 画布端点以完整身份生成原生键种子，直接复用最短路径执行器，不添加公开或虚构属性。
 */
public final class PathExploration {
    private PathExploration() {
    }

    public record Request(ElementLookup.Target start, ElementLookup.Target finish, List<String> types,
                          NeighborExpansion.Direction direction, int maxHops, Schema schema) {
    }

    public static Request prepare(String graph, Schema schema, String startId, String startLabel, String finishId, String finishLabel,
                                  NeighborExpansion.Direction direction, List<String> types, int maxHops) {
        if (direction == null || maxHops < 0)
            throw new IllegalArgumentException("路径方向不能为空，最大跳数必须为非负整数");
        var start = ElementLookup.decode(graph, schema, startId, startLabel);
        var finish = ElementLookup.decode(graph, schema, finishId, finishLabel);
        var selected = new LinkedHashSet<String>();
        if (types == null || types.isEmpty()) selected.addAll(schema.edges().keySet());
        else for (String type : types)
            if (type == null || !schema.edges().containsKey(type) || !selected.add(type))
                throw new IllegalArgumentException("路径关系类型不存在或重复");
        if (selected.size() > 32) throw new IllegalArgumentException("最短路径最多支持32种关系，请缩小关系筛选");
        var vertices = new LinkedHashMap<>(start.selected(schema).vertices());
        vertices.putAll(finish.selected(schema).vertices());
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        for (String type : selected) {
            var edge = schema.edges().get(type);
            edges.put(type, edge);
            for (String label : List.of(edge.from(), edge.to())) {
                vertices.put(label, schema.vertices().get(label));
                String primary = schema.identityLabel(label);
                vertices.put(primary, schema.vertices().get(primary));
            }
        }
        var identities = new LinkedHashMap<String, String>();
        vertices.keySet().forEach(label -> {
            if (!schema.identityLabel(label).equals(label)) identities.put(label, schema.identityLabel(label));
        });
        return new Request(start, finish, List.copyOf(selected), direction, maxHops, new Schema(vertices, edges, identities));
    }

    static Compiler.Plan seed(Schema schema, ElementLookup.Target target, Map<String, Map<String, String>> columns) throws SQLException {
        var mapping = schema.vertices().get(target.label());
        var ids = KeySql.columns("v", mapping.ids());
        var parameters = new ArrayList<Object>();
        String join = "";
        if (!target.identity().equals(target.label())) {
            var primary = schema.vertices().get(target.identity());
            // 成员及主身份必须同时存在；JOIN使任一来源重复键都能被LIMIT 2发现。
            join = " JOIN " + ident(primary.table()) + " p ON " + KeySql.equal(ids, KeySql.columns("p", primary.ids()));
        }
        return new Compiler.Plan("SELECT " + String.join(",", ids) + " FROM " + ident(mapping.table()) + " v" + join
                + " WHERE " + KeySql.in(ids, List.of(target.key(schema, columns)), parameters) + " LIMIT 2", parameters,
                new ResultShape(List.of(new ResultShape.Key(ids.size()))));
    }

    public static NeighborExpansion.Rows read(Request request, Map<String, Map<String, String>> columns, GraphElements.Runner runner,
                                              QueryCancellation cancellation, ShortestPathLimits limits) throws SQLException {
        return read(request, columns, runner, cancellation, limits, Query.ExecutionLimits.DEFAULT);
    }

    public static NeighborExpansion.Rows read(Request request, Map<String, Map<String, String>> columns,
            GraphElements.Runner runner, QueryCancellation cancellation, ShortestPathLimits limits,
            Query.ExecutionLimits executionLimits) throws SQLException {
        var start = seed(request.schema(), request.start(), columns);
        var finish = seed(request.schema(), request.finish(), columns);
        var relations = request.types().stream().map(type -> new VariablePath.Relation(type, List.of(), true)).toList();
        var execution = new ShortestPath(request.schema(), request.start().label(), request.finish().label(), relations, start, finish,
                ShortestPath.Direction.valueOf(request.direction().name()), request.maxHops(),
                List.of(new ShortestPath.Projection(ShortestPath.Value.PATH, null), new ShortestPath.Projection(ShortestPath.Value.LENGTH, null)), limits);
        var rows = execution.executeWithRunner(plan -> {
            var values = runner.run(plan);
            if (plan == start || plan == finish) {
                if (values.isEmpty()) throw new ElementLookup.NotFound();
                if (values.size() > 1) throw new SQLException("最短路径端点源身份键不唯一，请检查源数据");
            }
            return values;
        }, cancellation, executionLimits);
        return new NeighborExpansion.Rows(List.of("path", "hops"), rows, null, 0, 0);
    }
}
