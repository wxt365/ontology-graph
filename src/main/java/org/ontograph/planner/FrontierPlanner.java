package org.ontograph.planner;

import java.math.BigInteger;
import java.util.*;

import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;
import org.ontograph.planner.Compiler.Plan;

import static org.ontograph.planner.DorisScanSql.*;
import static org.ontograph.planner.MatchPattern.segmentNode;
import static org.ontograph.planner.QueryParameters.MAX_PARAMETERS;

/**
 * Frontier的有限跳数、关系分段及独立种子计划，不执行遍历或借用JDBC连接。
 * 早期跳数/方向检查和后期属性/参数检查保持原阶段；种子只下推完全依赖起点的条件。
 */
final class FrontierPlanner {
    private FrontierPlanner() {
    }

    record Segments(List<MatchPattern> patterns, List<CypherParser.NodeContext> nodes,
                    List<CypherParser.EdgeContext> syntaxEdges, List<Scan> edges,
                    List<Direction> directions, List<int[]> ranges) {
    }

    static List<int[]> ranges(Schema schema, List<MatchPattern> patterns, TraversalLimits limits) {
        if (patterns.stream().mapToInt(pattern -> pattern.syntax().edge().size()).sum() > 32)
            throw new IllegalArgumentException("Frontier 最多支持 32 个关系段");
        var ranges = new ArrayList<int[]>();
        int total = 0;
        for (var pattern : patterns)
            for (int i = 0; i < pattern.syntax().edge().size(); i++) {
                var a = pattern.syntax().node(i);
                var b = pattern.syntax().node(i + 1);
                var edge = pattern.syntax().edge(i);
                String left = a.label == null ? null : schema.identityLabel(a.label.getText());
                String right = b.label == null ? null : schema.identityLabel(b.label.getText());
                var types = QueryBindings.relationTypes(schema, edge.label, edge.alternatives);
                boolean direct = types.values().stream().anyMatch(mapping -> {
                    String from = schema.identityLabel(mapping.from()), to = schema.identityLabel(mapping.to());
                    boolean forward = from.equals(left) && to.equals(right), reverse = to.equals(left) && from.equals(right);
                    return edge.incoming != null ? reverse : edge.outgoing != null ? forward : forward || reverse;
                });
                if (edge.hopRange() == null && a.label != null && b.label != null && edge.label != null && !direct)
                    throw new IllegalArgumentException("关系方向与两端顶点标签不匹配");
                int[] range = edge.hopRange() == null ? new int[]{1, 1} : variableRange(edge.hopRange(), limits);
                total += range[1];
                if (total > limits.maxHops())
                    throw new IllegalArgumentException("整条 Frontier 路径最大跳数之和不能超过 " + limits.maxHops());
                ranges.add(range);
            }
        return ranges;
    }

    static List<VariablePath.Segment> segments(QueryParameters arguments, int inputParameterCount, Segments input) {
        var patterns = input.patterns;
        var patternNodes = input.nodes;
        var patternEdges = input.syntaxEdges;
        var edges = input.edges;
        var directions = input.directions;
        var ranges = input.ranges;
        var segments = new ArrayList<VariablePath.Segment>();
        int edgeBindings = 0;
        for (int i = 0; i < patternEdges.size(); i++) {
            var edge = patternEdges.get(i);
            var values = new LinkedHashMap<String, Object>();
            for (var pair : edge.pair()) {
                // 固定边的内联值已计入最终过滤参数，变长边的值在此另行计入输入预算。
                if (edge.hopRange() != null && inputParameterCount + ++edgeBindings > MAX_PARAMETERS)
                    throw new IllegalArgumentException("查询绑定值最多允许 " + MAX_PARAMETERS + " 个");
                String property = pair.name().getText();
                if (edges.get(i).types().values().stream().noneMatch(mapping -> mapping.properties().containsKey(property)))
                    throw new IllegalArgumentException("映射中没有边属性 " + property);
                if (values.putIfAbsent(property, arguments.literal(pair.literal())) != null)
                    throw new IllegalArgumentException("关系模式属性不能重复 " + property);
            }
            var relations = new ArrayList<VariablePath.Relation>();
            for (var entry : edges.get(i).types().entrySet()) {
                var edgeFilters = new ArrayList<VariablePath.Filter>();
                boolean eligible = true;
                for (var value : values.entrySet()) {
                    String column = entry.getValue().properties().get(value.getKey());
                    if (column == null) eligible = false;
                    else edgeFilters.add(new VariablePath.Filter(column, value.getValue()));
                }
                relations.add(new VariablePath.Relation(entry.getKey(), edgeFilters, eligible));
            }
            segments.add(new VariablePath.Segment(patternNodes.get(segmentNode(patterns, i)).label == null ? null : patternNodes.get(segmentNode(patterns, i)).label.getText(),
                    patternNodes.get(segmentNode(patterns, i) + 1).label == null ? null : patternNodes.get(segmentNode(patterns, i) + 1).label.getText(),
                    relations, directions.get(i).name(), ranges.get(i)[0], ranges.get(i)[1], edge.hopRange() != null));
        }
        return segments;
    }

    private static int[] variableRange(CypherParser.HopRangeContext hops, TraversalLimits limits) {
        boolean interval = hops.getText().contains("..");
        if (hops.lower == null && hops.upper == null || interval && hops.upper == null)
            throw new IllegalArgumentException("变长查询必须显式给出有限最大跳数");
        try {
            int min = hops.lower == null ? 1 : new BigInteger(hops.lower.getText()).intValueExact();
            int max = interval ? new BigInteger(hops.upper.getText()).intValueExact() : min;
            if (min < 0 || max < min || max > limits.maxHops()) throw new NumberFormatException();
            return new int[]{min, max};
        } catch (ArithmeticException | NumberFormatException error) {
            throw new IllegalArgumentException("变长跳数必须是非负整数，且最小值不大于最大值，最大值不超过 " + limits.maxHops());
        }
    }

    static Plan seeds(Schema schema, QueryParameters arguments, CypherParser.PatternContext pattern, List<CypherParser.PredicateContext> predicates, TraversalLimits limits) {
        var binding = new QueryBindings(false);
        var conditions = new QueryPredicates(arguments, binding, new ListPredicatePlanner());
        var filters = new ArrayList<String>();
        var node = pattern.node(0);
        var identityTypes = new LinkedHashMap<>(schema.vertices());
        schema.identityLabels().keySet().forEach(identityTypes::remove);
        var scan = binding.bind("s", node.var, node.label, node.label == null ? identityTypes : schema.vertices(), false);
        for (var pair : node.pair()) {
            filters.add(scan.property(pair.name().getText()) + " = ?");
            conditions.parameter(arguments.literal(pair.literal()));
        }
        // 只下推完整依赖起点的合取项。跨端点 OR/NOT 条件留到命中后，不能借此剪掉中间节点。
        if (node.var != null) for (var predicate : predicates) {
            var disjunction = predicate.disjunction();
            if (disjunction.conjunction().size() == 1) {
                for (var term : disjunction.conjunction(0).negation()) {
                    if (seedable(term, node.var.getText(), scan)) {
                        var atom = term.predicateAtom();
                        String condition = conditions.atom(atom);
                        filters.add(term.notOps.size() % 2 == 0 ? condition : "NOT (" + condition + ")");
                    }
                }
            } else if (seedable(predicate, node.var.getText(), scan))
                filters.add("(" + conditions.predicate(predicate) + ")");
        }
        var keys = new ArrayList<String>();
        var shape = new ArrayList<ResultShape.Column>();
        if (scan.types().size() > 1) {
            keys.add("s.mapped_label");
            shape.add(new ResultShape.Scalar());
        }
        // 每个 UNION 分支仅填充自己的原生分量，组装后每种类型仍占一个逻辑单元格。
        scan.types().forEach((label, mapping) -> {
            if (scan.types().size() == 1 && mapping.ids().size() == 1) keys.add("s.gid");
            else keys.addAll(nativeKeys(scan, label, mapping.ids()));
            shape.add(new ResultShape.Key(mapping.ids().size()));
        });
        return new Plan("SELECT DISTINCT " + String.join(",", keys) + " FROM " + scan.source(schema, Direction.OUT)
                + (filters.isEmpty() ? "" : " WHERE " + String.join(" AND ", filters))
                + " LIMIT " + (limits.maxSeeds() + 1), List.copyOf(conditions.parameters()), new ResultShape(shape));
    }

    private static boolean seedable(org.antlr.v4.runtime.tree.ParseTree node, String variable, Scan scan) {
        if (node instanceof CypherParser.QuantifiedPredicateContext
                || node instanceof CypherParser.PredicateValueContext value && value.path != null) return false;
        if (node instanceof CypherParser.PropContext property && (!property.var.getText().equals(variable)
                || scan.types().values().stream().noneMatch(mapping -> mapping.properties().containsKey(property.key.getText()))))
            return false;
        for (int i = 0; i < node.getChildCount(); i++) if (!seedable(node.getChild(i), variable, scan)) return false;
        return true;
    }
}
