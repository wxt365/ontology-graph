package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;

import static org.ontograph.metadata.Schema.ident;
import static org.ontograph.planner.Compiler.Plan;
import static org.ontograph.planner.Compiler.ReadQuery;
import static org.ontograph.planner.QueryParameters.MAX_PARAMETERS;

/**
 * 只构建最短路径BFS计划：端点查找、关系筛选、返回投影和依赖登记在同一分支完成。
 * 不访问JDBC或执行搜索；查找参数、原生键顺序、LIMIT 2歧义判断及执行预算保持原合同。
 */
final class ShortestPathPlanner {
    private ShortestPathPlanner() {
    }

    static ReadQuery plan(Schema schema, CypherParser.ShortestQueryContext query, ShortestPathLimits limits,
                          QueryParameters arguments, QueryBindings binding) {
        var initial = query.start;
        var terminal = query.finish;
        if (initial.var == null || terminal.var == null || initial.label == null || terminal.label == null
                || initial.pair().isEmpty() || terminal.pair().isEmpty())
            throw new IllegalArgumentException("最短路径的两个端点需各指定变量、标签及至少一个等值属性");
        String a = initial.var.getText(), b = terminal.var.getText(), path = query.path.getText();
        if (a.equals(b) || path.equals(a) || path.equals(b) || !a.equals(query.startRef.getText()) || !b.equals(query.endRef.getText()))
            throw new IllegalArgumentException("最短路径要求不同端点变量及匹配的路径引用");
        String from = initial.label.getText(), to = terminal.label.getText();
        var startMapping = schema.vertices().get(from);
        var finishMapping = schema.vertices().get(to);
        if (startMapping == null || finishMapping == null) throw new IllegalArgumentException("最短路径端点标签未定义");
        var relationship = query.shortestEdge();
        if (relationship.incoming != null && relationship.outgoing != null)
            throw new IllegalArgumentException("关系模式只能指定一个箭头");
        var direction = relationship.incoming != null ? ShortestPath.Direction.IN : relationship.outgoing != null ? ShortestPath.Direction.OUT : ShortestPath.Direction.BOTH;
        int maxHops = Integer.MAX_VALUE;
        if (relationship.maxHops != null) {
            try {
                maxHops = new BigInteger(relationship.maxHops.getText()).intValueExact();
                if (maxHops < 0) throw new NumberFormatException();
            } catch (ArithmeticException | NumberFormatException error) {
                throw new IllegalArgumentException("最短路径最大跳数必须是 0 到 2147483647 的整数");
            }
        }
        var types = QueryBindings.relationTypes(schema, relationship.label, relationship.alternatives);
        if (types.size() > 32) throw new IllegalArgumentException("最短路径最多允许 32 种关系类型，请缩小范围");
        var values = new LinkedHashMap<String, Object>();
        for (var pair : relationship.pair()) {
            String key = pair.name().getText();
            if (values.size() + initial.pair().size() + terminal.pair().size() >= MAX_PARAMETERS)
                throw new IllegalArgumentException("查询绑定值最多允许 " + MAX_PARAMETERS + " 个");
            if (types.values().stream().noneMatch(mapping -> mapping.properties().containsKey(key)))
                throw new IllegalArgumentException("映射中没有边属性 " + key);
            if (values.putIfAbsent(key, arguments.literal(pair.literal())) != null)
                throw new IllegalArgumentException("关系模式属性不能重复 " + key);
        }
        var relations = new ArrayList<VariablePath.Relation>();
        types.forEach((label, mapping) -> {
            var filters = new ArrayList<VariablePath.Filter>();
            boolean eligible = true;
            for (var entry : values.entrySet()) {
                String column = mapping.properties().get(entry.getKey());
                if (column == null) eligible = false;
                else filters.add(new VariablePath.Filter(column, entry.getValue()));
            }
            relations.add(new VariablePath.Relation(label, filters, eligible));
        });
        var projections = new ArrayList<ShortestPath.Projection>();
        var columns = new ArrayList<String>();
        for (var returned : query.shortestReturn()) {
            ShortestPath.Value value;
            String property = null;
            if (returned.lengthRef != null) {
                if (!path.equals(returned.lengthRef.getText()))
                    throw new IllegalArgumentException("length 必须引用最短路径变量");
                value = ShortestPath.Value.LENGTH;
            } else if (returned.nullRef != null) {
                if (!path.equals(returned.nullRef.getText()) || !path.equals(returned.legacyLengthRef.getText()) || !returned.unreachable.getText().equals("-1"))
                    throw new IllegalArgumentException("IC13 CASE 要求匹配的路径引用及不可达值 -1");
                value = ShortestPath.Value.LEGACY_LENGTH;
            } else if (returned.function != null) {
                if (!path.equals(returned.listRef.getText()))
                    throw new IllegalArgumentException("列表函数必须引用最短路径变量");
                value = returned.function.getText().equalsIgnoreCase("NODES") ? ShortestPath.Value.NODES : ShortestPath.Value.RELATIONSHIPS;
            } else if (returned.element != null) {
                String name = returned.element.getText();
                if (path.equals(name)) value = ShortestPath.Value.PATH;
                else if (a.equals(name)) value = ShortestPath.Value.START;
                else if (b.equals(name)) value = ShortestPath.Value.FINISH;
                else throw new IllegalArgumentException("未定义的最短路径返回变量 " + name);
            } else {
                var prop = returned.prop();
                String name = prop.var.getText();
                property = prop.key.getText();
                var mapping = a.equals(name) ? startMapping : b.equals(name) ? finishMapping : null;
                if (mapping == null) throw new IllegalArgumentException("最短路径属性投影只能引用端点变量");
                if (!mapping.properties().containsKey(property))
                    throw new IllegalArgumentException("映射中没有属性 " + property);
                value = a.equals(name) ? ShortestPath.Value.START_PROPERTY : ShortestPath.Value.FINISH_PROPERTY;
            }
            projections.add(new ShortestPath.Projection(value, property));
            columns.add(returned.alias == null ? returned.getText() : returned.alias.getText());
        }
        if (values.size() + initial.pair().size() + terminal.pair().size() > MAX_PARAMETERS)
            throw new IllegalArgumentException("查询绑定值最多允许 " + MAX_PARAMETERS + " 个");
        var execution = new ShortestPath(schema, from, to, relations, endpointLookup(startMapping, initial.pair(), arguments),
                endpointLookup(finishMapping, terminal.pair(), arguments), direction, maxHops, projections, limits);
        binding.reference(false, Map.of(from, startMapping), initial.pair().stream().map(pair -> pair.name().getText()).toList(), false);
        binding.reference(false, Map.of(to, finishMapping), terminal.pair().stream().map(pair -> pair.name().getText()).toList(), false);
        binding.reference(true, types, values.keySet(), false);
        for (var projection : projections)
            switch (projection.value()) {
                case PATH, NODES, START, FINISH -> {
                    if (projection.value() == ShortestPath.Value.START)
                        binding.reference(false, Map.of(from, startMapping), List.of(), true);
                    else if (projection.value() == ShortestPath.Value.FINISH)
                        binding.reference(false, Map.of(to, finishMapping), List.of(), true);
                    else {
                        var vertices = new LinkedHashMap<String, Schema.Mapping>();
                        vertices.put(from, startMapping);
                        vertices.put(to, finishMapping);
                        types.values().forEach(edge -> {
                            vertices.put(edge.from(), schema.vertices().get(edge.from()));
                            vertices.put(edge.to(), schema.vertices().get(edge.to()));
                        });
                        binding.reference(false, vertices, List.of(), true);
                    }
                    if (projection.value() == ShortestPath.Value.PATH) binding.reference(true, types, List.of(), true);
                }
                case RELATIONSHIPS -> binding.reference(true, types, List.of(), true);
                case START_PROPERTY ->
                        binding.reference(false, Map.of(from, startMapping), List.of(projection.property()), false);
                case FINISH_PROPERTY ->
                        binding.reference(false, Map.of(to, finishMapping), List.of(projection.property()), false);
                default -> {
                }
            }
        return new ReadQuery(execution, List.copyOf(columns));
    }

    private static Plan endpointLookup(Schema.Mapping vertex, List<CypherParser.PairContext> pairs, QueryParameters arguments) {
        var predicates = new ArrayList<String>();
        var values = new ArrayList<Object>();
        var seen = new HashSet<String>();
        for (var pair : pairs) {
            String property = pair.name().getText();
            if (!seen.add(property)) throw new IllegalArgumentException("端点模式属性不能重复 " + property);
            String column = vertex.properties().get(property);
            if (column == null) throw new IllegalArgumentException("映射中没有属性 " + property);
            predicates.add(ident(column) + " = ?");
            values.add(arguments.literal(pair.literal()));
        }
        var ids = KeySql.columns("", vertex.ids());
        // 至多读取两行即可区分端点不存在、唯一匹配和匹配歧义。
        return new Plan("SELECT " + String.join(",", ids) + " FROM " + ident(vertex.table()) + " WHERE " + String.join(" AND ", predicates)
                + " AND " + KeySql.present(ids) + " LIMIT 2", List.copyOf(values), new ResultShape(List.of(new ResultShape.Key(ids.size()))));
    }

}
