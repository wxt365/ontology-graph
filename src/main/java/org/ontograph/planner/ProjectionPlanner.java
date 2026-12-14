package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;

import static org.ontograph.planner.Compiler.pathField;
import static org.ontograph.planner.DorisScanSql.*;

/**
 * 编译RETURN、聚合、排序及分页语义，同时登记图值形状、原生列和实际映射依赖。
 * 本次查询的列登记完成后才交给DorisQuerySql渲染扫描；不执行JDBC或跨请求保存状态。
 */
final class ProjectionPlanner {
    record Match(boolean frontier, List<MatchPattern> patterns, List<Scan> nodes, List<Scan> edges,
                 Map<String, Integer> paths, Map<Scan, Integer> traversalNodes,
                 Map<Scan, Integer> fixedTraversalEdges) {
    }

    record Result(List<String> projection, List<String> groups, List<String> order, ResultShape shape,
                  List<String> columns, Map<Integer, VariablePath.ValueKind> pathColumns,
                  boolean aggregated, int limit, Long skip) {
    }

    private final QueryBindings binding;
    private final ListPredicatePlanner listPredicates;
    // 保留编译器的身份索引引用，不能复制为按Scan值相等比较的Map。
    private final Map<Scan, Integer> traversalNodes, fixedTraversalEdges;

    private ProjectionPlanner(QueryBindings binding, ListPredicatePlanner listPredicates, Match match) {
        this.binding = binding;
        this.listPredicates = listPredicates;
        this.traversalNodes = match.traversalNodes;
        this.fixedTraversalEdges = match.fixedTraversalEdges;
    }

    static Result plan(Schema schema, CypherParser.QueryContext query, int limit, Match match,
                       QueryBindings binding, ListPredicatePlanner listPredicates) {
        return new ProjectionPlanner(binding, listPredicates, match).project(schema, query, limit, match);
    }

    private Result project(Schema schema, CypherParser.QueryContext query, int limit, Match match) {
        boolean variable = match.frontier;
        var patterns = match.patterns;
        var nodes = match.nodes;
        var edges = match.edges;
        var paths = match.paths;
        List<String> projection = new ArrayList<>(), groups = new ArrayList<>(), order = new ArrayList<>();
        List<ResultShape.Column> shapes = new ArrayList<>();
        Set<String> elementAliases = new HashSet<>();
        List<String> columns = new ArrayList<>();
        var pathColumns = new LinkedHashMap<Integer, VariablePath.ValueKind>();
        // 用列位置解析排序别名，重复别名用 -1 标记歧义。
        Map<String, Integer> aliases = new HashMap<>();
        for (var item : query.item()) {
            var expr = item.expr();
            if (item.alias != null) aliases.merge(item.alias.getText(), projection.size(), (a, b) -> -1);
            columns.add(item.alias == null ? expr.getText() : item.alias.getText());
            if (expr.element != null) {
                int start = projection.size();
                if (paths.containsKey(expr.element.getText())) {
                    int path = paths.get(expr.element.getText());
                    var pattern = patterns.get(path);
                    if (variable) {
                        projection.add("m." + pathField("path_id", path));
                        shapes.add(new ResultShape.Scalar());
                        pathColumns.put(columns.size() - 1, VariablePath.ValueKind.PATH);
                        binding.reference(false, listPredicates.source("NODES(" + expr.element.getText() + ")").types(), List.of(), true);
                        binding.reference(true, listPredicates.source("RELATIONSHIPS(" + expr.element.getText() + ")").types(), List.of(), true);
                    } else {
                        var elements = new ArrayList<ResultShape.Element>();
                        for (int i = 0; i < pattern.syntax().node().size(); i++) {
                            elements.add(element(schema, nodes.get(pattern.nodeStart() + i), projection));
                            if (i < pattern.syntax().edge().size())
                                elements.add(element(schema, edges.get(pattern.segmentStart() + i), projection));
                        }
                        shapes.add(new ResultShape.Path(elements));
                    }
                } else if (binding.relationshipLists().containsKey(binding.variable(expr.element))) {
                    projection.add("m.trail_" + binding.relationshipLists().get(binding.variable(expr.element)));
                    shapes.add(new ResultShape.Scalar());
                    pathColumns.put(columns.size() - 1, VariablePath.ValueKind.EDGES);
                    binding.reference(true, binding.variable(expr.element).types(), List.of(), true);
                } else shapes.add(element(schema, binding.variable(expr.element), projection));
                groups.addAll(projection.subList(start, projection.size()));
                if (item.alias != null) elementAliases.add(item.alias.getText());
            } else if (expr.lengthRef != null) {
                Integer path = paths.get(expr.lengthRef.getText());
                if (path == null) throw new IllegalArgumentException("length 必须引用已定义的路径变量");
                String length = variable ? "m." + pathField("hops", path)
                        : "CAST(" + patterns.get(path).syntax().edge().size() + " AS INT)";
                projection.add(length);
                groups.add(length);
                shapes.add(new ResultShape.Scalar());
            } else if (expr.function != null) {
                shapes.add(new ResultShape.Scalar());
                if (expr.var != null && (paths.containsKey(expr.var.getText())
                        || binding.relationshipLists().containsKey(binding.variables().get(expr.var.getText())))) {
                    if (!expr.function.getText().equalsIgnoreCase("COUNT"))
                        throw new IllegalArgumentException("路径/关系列表目前只支持 COUNT 聚合");
                    if (variable) {
                        String id = paths.containsKey(expr.var.getText()) ? "m." + pathField("path_id", paths.get(expr.var.getText()))
                                : "m.trail_" + binding.relationshipLists().get(binding.variables().get(expr.var.getText()));
                        projection.add("COUNT(" + (expr.distinct == null ? "" : "DISTINCT ") + id + ")");
                    } else {
                        var pattern = patterns.get(paths.get(expr.var.getText()));
                        var tokens = new ArrayList<String>();
                        for (int i = 0; i < pattern.syntax().node().size(); i++) {
                            tokens.add(elementToken(schema, nodes.get(pattern.nodeStart() + i)));
                            if (i < pattern.syntax().edge().size())
                                tokens.add(elementToken(schema, edges.get(pattern.segmentStart() + i)));
                        }
                        projection.add(expr.distinct == null ? "COUNT(*)" : "COUNT(DISTINCT " + String.join(",", tokens) + ")");
                    }
                } else projection.add(aggregate(schema, expr));
            } else {
                shapes.add(new ResultShape.Scalar());
                String prop = binding.property(expr.prop());
                projection.add(prop);
                groups.add(prop);
            }
        }
        if (projection.size() > MAX_RESULT_PROJECTION_COLUMNS)
            throw new IllegalArgumentException("返回属性过多，Doris 扁平投影最多 "
                    + MAX_RESULT_PROJECTION_COLUMNS + " 列");
        boolean aggregated = groups.size() != projection.size();
        for (var item : query.orderItem()) {
            var value = item.orderValue();
            var key = value.orderKey();
            String expression;
            if (key.prop() != null) {
                expression = binding.property(key.prop());
                if (aggregated && !groups.contains(expression))
                    throw new IllegalArgumentException("聚合排序字段必须是分组字段");
            } else {
                String alias = key.name().getText();
                Integer index = aliases.get(alias);
                if (index == null || index < 0) throw new IllegalArgumentException("排序别名不存在或有歧义 " + alias);
                if (elementAliases.contains(alias)) throw new IllegalArgumentException("图元素不能直接排序，请指定属性");
                expression = projection.get(index);
            }
            if (query.distinct != null && !projection.contains(expression))
                throw new IllegalArgumentException("DISTINCT 排序必须引用已返回的标量属性或别名");
            if (value.getChildCount() > 1) expression = "TRY_CAST(" + expression + " AS BIGINT)";
            if (item.direction != null && item.direction.getText().equalsIgnoreCase("DESC"))
                order.add(expression + " DESC NULLS FIRST");
            else order.add(expression + " ASC NULLS LAST");
        }
        if (query.limit != null) {
            try {
                var requested = new BigInteger(query.limit.getText());
                if (requested.signum() < 0) throw new NumberFormatException();
                limit = requested.min(BigInteger.valueOf(limit)).intValueExact();
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("LIMIT 必须是非负整数");
            }
        }
        // 先收集所有属性依赖，再生成每个 Doris 扫描分支的列投影。
        long skip = 0;
        if (query.skip != null) {
            try {
                skip = new BigInteger(query.skip.getText()).longValueExact();
                if (skip < 0) throw new NumberFormatException();
            } catch (ArithmeticException | NumberFormatException error) {
                throw new IllegalArgumentException("SKIP 必须是 0 到 9223372036854775807 的整数");
            }
        }
        if (skip > Long.MAX_VALUE - limit)
            throw new IllegalArgumentException("SKIP 与有效 LIMIT 之和不能超过 64 位整数上限");
        return new Result(projection, groups, order, new ResultShape(shapes), List.copyOf(columns), pathColumns,
                aggregated, limit, query.skip == null ? null : skip);
    }

    private String aggregate(Schema schema, CypherParser.ExprContext expression) {
        String function = expression.function.getText().toUpperCase(Locale.ROOT);
        String distinct = expression.distinct == null ? "" : "DISTINCT ";
        if (expression.var != null) {
            if (!function.equals("COUNT")) throw new IllegalArgumentException(function + " 必须使用属性参数");
            var scan = binding.variable(expression.var);
            if (traversalNodes.containsKey(scan)) {
                String token = "m.node_token_" + traversalNodes.get(scan);
                return expression.distinct == null ? "COUNT(" + token + ")" : "MULTI_DISTINCT_COUNT(" + token + ")";
            }
            if (fixedTraversalEdges.containsKey(scan)) {
                String token = "m.edge_token_" + fixedTraversalEdges.get(scan);
                return expression.distinct == null ? "COUNT(" + token + ")" : "MULTI_DISTINCT_COUNT(" + token + ")";
            }
            String id = scan.alias() + ".gid";
            if (expression.distinct == null) return "COUNT(" + id + ")";
            if (scan.types().size() == 1) {
                var entry = scan.types().entrySet().iterator().next();
                return entry.getValue().ids().size() == 1 ? "MULTI_DISTINCT_COUNT(" + id + ")"
                        : "COUNT(DISTINCT " + String.join(",", nativeKeys(scan, entry.getKey(), entry.getValue().ids())) + ")";
            }
            return "MULTI_DISTINCT_COUNT(" + elementToken(schema, scan) + ")";
        }
        if (expression.star != null) {
            if (!function.equals("COUNT") || expression.distinct != null)
                throw new IllegalArgumentException("只有 COUNT(*) 支持星号参数");
            return "COUNT(*)";
        }
        String result = function + "(" + distinct + binding.property(expression.prop()) + ")";
        return function.equals("SUM") ? "COALESCE(" + result + ", 0)" : result;
    }

    private ResultShape.Element element(Schema schema, Scan scan, List<String> projection) {
        binding.returned(scan);
        projection.add(scan.alias() + ".mapped_label");
        var types = new ArrayList<ResultShape.ElementType>();
        scan.types().forEach((label, mapping) -> {
            types.add(new ResultShape.ElementType(label, mapping));
            mapping.ids().forEach(column -> nativeColumn(scan, label, column, projection));
            if (scan.edge()) {
                mapping.sources().forEach(column -> nativeColumn(scan, label, column, projection));
                mapping.targets().forEach(column -> nativeColumn(scan, label, column, projection));
            }
            mapping.properties().values().forEach(column -> nativeColumn(scan, label, column, projection));
        });
        return new ResultShape.Element(schema, scan.edge(), List.copyOf(types));
    }
}
