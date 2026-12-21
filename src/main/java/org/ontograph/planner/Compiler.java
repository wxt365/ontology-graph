package org.ontograph.planner;

import java.util.*;

import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.executor.sql.FixedPathSql;
import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;
import org.ontograph.parser.CypherSyntax;

import static org.ontograph.planner.DorisScanSql.*;
import static org.ontograph.planner.MatchPattern.segmentClause;

/**
 * 将当前支持的 Cypher 子集编译成单条 Doris SQL，或生成由 Java 分层执行的遍历计划。
 * 表名和列名从图映射解析，查询字面量和命名参数由 JDBC 绑定。
 * <p>阅读顺序：解析与护栏 → MATCH变量绑定 → 谓词/投影 → 执行策略与SQL装配。
 * 每次编译创建独立实例；本类只生成计划，不持有连接，也不缓存跨请求的变量状态。
 */
public final class Compiler {
    /**
     * 普通查询的默认返回行数上限，不限制Doris源表规模或实际扫描行数。
     * <p>HTTP/Bolt通过graph.query.max-result-rows覆盖此默认值；未装配Spring的简化编译和命令行入口
     * 使用本常量。服务额外读取一行判断truncated，显式较小LIMIT仍生效。
     * <p>提高上限会增加结果组装、传输和客户端消费的开销；单行/累计字节及遍历预算仍独立生效。
     */
    public static final int MAX_ROWS = 100_000;
    /**
     * 单个IN列表默认最多1000个值，用于控制SQL占位符和计划构造开销，不是Doris的硬限制。
     * HTTP/Bolt使用graph.query.max-list-values覆盖；总绑定值预算仍独立校验。
     */
    public static final int DEFAULT_MAX_LIST_VALUES = 1000;
    /** 普通固定模式的单SQL分界；更深模式须先满足身份键锚定的选择条件。 */
    private static final int DEFAULT_FIXED_SQL_HOPS = 3;
    /** 锚定固定链最多8跳，限制Doris连接计划至多17个表别名，不推广到无锚点或多模式。 */
    private static final int MAX_ANCHORED_SQL_HOPS = 8;

    /** 配置装配复用编译器的预算边界，避免服务校验与实际编译的允许范围分离。 */
    public static void validateMaxListValues(int maximum) {
        QueryParameters.validateListLimit(maximum);
    }

    /**
     * 执行计划只有单SQL和遍历两类；协议层不需要根据Cypher文本猜测执行方式。
     */
    public sealed interface Execution permits Plan, TraversalExecution {
    }

    /**
     * 遍历模块的执行契约；密封根仍区分单SQL计划与遍历，跨包实现不依赖具体执行器分派。
     */
    public non-sealed interface TraversalExecution extends Execution {
        default List<List<Object>> execute(java.sql.Connection db,
                org.ontograph.executor.QueryCancellation cancellation) throws java.sql.SQLException {
            return execute(db, cancellation, org.ontograph.executor.sql.Query.ExecutionLimits.DEFAULT);
        }

        /** 预算随请求传递，执行器不得退回固定字节上限。 */
        List<List<Object>> execute(java.sql.Connection db, org.ontograph.executor.QueryCancellation cancellation,
                org.ontograph.executor.sql.Query.ExecutionLimits limits)
                throws java.sql.SQLException;
    }

    /**
     * SQL 与按占位符出现顺序排列的 JDBC 参数。
     */
    public record Plan(String sql, List<Object> parameters, ResultShape shape) implements Execution {
        public Plan(String sql, List<Object> parameters) {
            this(sql, parameters, new ResultShape(List.of()));
        }
    }

    /**
     * columns是用户可见列，底层SQL的辅助身份列由结果形状负责折叠。
     */
    public record ReadQuery(Execution execution, List<String> columns, boolean batchableVertices) {
        public ReadQuery(Execution execution, List<String> columns) {
            this(execution, columns, false);
        }
    }

    /**
     * bindings只描述查询实际依赖的映射，用于资产口径检查，不等于整张图的映射。
     */
    public record Analysis(ReadQuery query, Schema bindings, Set<String> parameters) {
    }

    /**
     * 简化入口仅接受单SQL计划；需要逐层执行的查询应使用返回ReadQuery的重载。
     */
    public static Plan compile(Schema schema, String cypher) {
        var execution = compile(schema, cypher, Map.of(), MAX_ROWS).execution();
        if (execution instanceof Plan plan) return plan;
        throw new IllegalArgumentException("该路径计划需要遍历执行入口以保留执行期限和预算");
    }

    public static ReadQuery compile(Schema schema, String cypher, Map<String, Object> arguments, int limit) {
        return compile(schema, cypher, arguments, limit, TraversalLimits.DEFAULT);
    }

    public static ReadQuery compile(Schema schema, String cypher, Map<String, Object> arguments, int limit, TraversalLimits limits) {
        return compile(schema, cypher, arguments, limit, limits, ShortestPathLimits.DEFAULT);
    }

    public static ReadQuery compile(Schema schema, String cypher, Map<String, Object> arguments, int limit, TraversalLimits limits,
                                    ShortestPathLimits shortestLimits) {
        return compile(schema, cypher, arguments, limit, limits, shortestLimits, DEFAULT_MAX_LIST_VALUES);
    }

    /** 列表预算属于当前实例/请求，不修改共享静态默认值。 */
    public static ReadQuery compile(Schema schema, String cypher, Map<String, Object> arguments, int limit,
            TraversalLimits limits, ShortestPathLimits shortestLimits, int maxListValues) {
        return analyze(schema, cypher, arguments, limit, limits, shortestLimits, maxListValues, false).query();
    }

    /**
     * 分析复用同一编译结果；依赖来自实际绑定，不用字符串匹配推测标签和参数。
     */
    public static Analysis analyze(Schema schema, String cypher, Map<String, Object> arguments, int limit, TraversalLimits limits,
                                   ShortestPathLimits shortestLimits) {
        return analyze(schema, cypher, arguments, limit, limits, shortestLimits, DEFAULT_MAX_LIST_VALUES);
    }

    /** 资产及发布影响分析与实际查询使用相同的列表预算。 */
    public static Analysis analyze(Schema schema, String cypher, Map<String, Object> arguments, int limit,
            TraversalLimits limits, ShortestPathLimits shortestLimits, int maxListValues) {
        return analyze(schema, cypher, arguments, limit, limits, shortestLimits, maxListValues, true);
    }

    private static Analysis analyze(Schema schema, String cypher, Map<String, Object> arguments, int limit, TraversalLimits limits,
                                    ShortestPathLimits shortestLimits, int maxListValues, boolean dependencies) {
        Schema.validate(schema);
        // HTTP 与命令行入口都先检查输入，再交给语法解析器。
        CypherSyntax.validateText(cypher);
        var inputs = QueryParameters.validate(arguments, maxListValues);
        return bind(schema, CypherSyntax.parse(cypher), inputs, limit, limits, shortestLimits, dependencies);
    }

    /** 资产入口已解析过语句以区分过程，继续使用同一语法树收集绑定依赖。 */
    public static Analysis analyzeParsed(Schema schema, CypherSyntax.Parsed syntax, Map<String, Object> arguments,
            int limit, TraversalLimits limits, ShortestPathLimits shortestLimits, int maxListValues) {
        Schema.validate(schema);
        return bind(schema, syntax, QueryParameters.validate(arguments, maxListValues), limit, limits, shortestLimits, true);
    }

    private static Analysis bind(Schema schema, CypherSyntax.Parsed syntax, QueryParameters inputs, int limit,
            TraversalLimits limits, ShortestPathLimits shortestLimits, boolean dependencies) {
        var statement = syntax.statement();
        if (statement.procedureQuery() != null)
            throw new IllegalArgumentException("内置过程须使用查询执行入口，当前不支持资产绑定分析或SQL编译");
        var compiler = new Compiler(inputs, dependencies);
        var query = statement.shortestQuery() != null ? ShortestPathPlanner.plan(schema, statement.shortestQuery(), shortestLimits, inputs, compiler.binding)
                : compiler.plan(schema, statement.query(), limit, limits);
        if (!dependencies) return new Analysis(query, null, Set.of());
        return new Analysis(query, compiler.binding.dependencies(schema, compiler.listPredicates.localScans()), syntax.parameters());
    }

    private final QueryParameters arguments;
    private final QueryBindings binding;

    private Compiler(QueryParameters arguments, boolean collectDependencies) {
        this.arguments = arguments;
        this.binding = new QueryBindings(collectDependencies);
        this.conditions = new QueryPredicates(arguments, binding, listPredicates);
    }

    // 计划状态与变量绑定分离；参数顺序仍跟随过滤条件顺序。

    private final List<String> filters = new ArrayList<>();
    private final Map<Scan, Integer> fixedTraversalEdges = new IdentityHashMap<>();
    // 查询内顶点索引用于 COUNT/DISTINCT；标签分列的原生键用于关联，二者不经 gid 公共类型转换。
    private final Map<Scan, Integer> traversalNodes = new IdentityHashMap<>();
    private final ListPredicatePlanner listPredicates = new ListPredicatePlanner();
    private final QueryPredicates conditions;

    public static String pathField(String name, int pattern) {
        return pattern == 0 ? name : name + "_" + pattern;
    }

    private static boolean containsQuantifier(org.antlr.v4.runtime.tree.ParseTree tree) {
        if (tree instanceof CypherParser.QuantifiedPredicateContext) return true;
        for (int i = 0; i < tree.getChildCount(); i++) if (containsQuantifier(tree.getChild(i))) return true;
        return false;
    }

    private ReadQuery plan(Schema schema, CypherParser.QueryContext query, int limit, TraversalLimits limits) {
        var patterns = new ArrayList<MatchPattern>();
        var patternNodes = new ArrayList<CypherParser.NodeContext>();
        var patternEdges = new ArrayList<CypherParser.EdgeContext>();
        var predicates = new ArrayList<CypherParser.PredicateContext>();
        var paths = new LinkedHashMap<String, Integer>();
        var visible = new HashSet<String>();
        for (int clause = 0; clause < query.matchClause().size(); clause++) {
            var match = query.matchClause(clause);
            for (var pattern : match.pattern()) {
                if (patterns.size() >= 32) throw new IllegalArgumentException("一条查询最多支持 32 个模式");
                if (pattern.path != null && paths.putIfAbsent(pattern.path.getText(), patterns.size()) != null)
                    throw new IllegalArgumentException("路径变量不能重复 " + pattern.path.getText());
                if (pattern.path != null) visible.add(pattern.path.getText());
                patterns.add(new MatchPattern(pattern, patternNodes.size(), patternEdges.size(), clause));
                patternNodes.addAll(pattern.node());
                patternEdges.addAll(pattern.edge());
                pattern.node().forEach(node -> {
                    if (node.var != null) visible.add(node.var.getText());
                });
                pattern.edge().forEach(edge -> {
                    if (edge.var != null) visible.add(edge.var.getText());
                });
            }
            if (match.predicate() != null) {
                QueryBindings.validateVisible(match.predicate(), visible);
                predicates.add(match.predicate());
            }
        }
        // 身份键已定位的有界固定链允许Doris一次完成连接，避免逐层往返。
        boolean hasQuantifiers = predicates.stream().anyMatch(Compiler::containsQuantifier);
        boolean anchoredSql = !hasQuantifiers && patterns.size() == 1
                && patternEdges.size() > DEFAULT_FIXED_SQL_HOPS
                && patternEdges.size() <= Math.min(MAX_ANCHORED_SQL_HOPS, limits.maxHops())
                && patternEdges.stream().allMatch(edge -> edge.hopRange() == null && edge.label != null && edge.alternatives.isEmpty())
                && patternNodes.stream().allMatch(node -> node.label != null)
                && (identityAnchor(schema, patternNodes.getFirst()) || identityAnchor(schema, patternNodes.getLast()));
        boolean variable = hasQuantifiers || patternEdges.stream().anyMatch(edge -> edge.hopRange() != null)
                || patternEdges.size() > DEFAULT_FIXED_SQL_HOPS && !anchoredSql;
        conditions.frontier(variable);
        var ranges = variable ? FrontierPlanner.ranges(schema, patterns, limits) : List.<int[]>of();
        List<Scan> nodes = new ArrayList<>(), edges = new ArrayList<>();
        List<Direction> directions = new ArrayList<>();
        // 无标签模式只扫描身份主标签，避免同一个顶点经由子标签再次出现。
        var identityTypes = new LinkedHashMap<>(schema.vertices());
        schema.identityLabels().keySet().forEach(identityTypes::remove);
        for (var node : patternNodes) {
            Scan scan = binding.bind("v" + nodes.size(), node.var, node.label, node.label == null ? identityTypes : schema.vertices(), false);
            if (variable) traversalNodes.put(scan, nodes.size());
            nodes.add(scan);
            for (var pair : node.pair()) {
                filters.add(scan.property(pair.name().getText()) + " = ?");
                conditions.parameter(arguments.literal(pair.literal()));
            }
        }
        for (var edge : patternEdges) {
            if (edge.incoming != null && edge.outgoing != null)
                throw new IllegalArgumentException("关系模式只能指定一个箭头");
            directions.add(edge.incoming != null ? Direction.IN
                    : edge.outgoing != null ? Direction.OUT : Direction.BOTH);
            Scan scan = binding.bind("e" + edges.size(), edge.var, null, edgeTypes(schema, edge), true);
            if (edge.hopRange() != null) binding.relationshipList(scan, edges.size());
            else {
                if (variable) fixedTraversalEdges.put(scan, edges.size());
                for (var pair : edge.pair()) {
                    filters.add(scan.property(pair.name().getText()) + " = ?");
                    conditions.parameter(arguments.literal(pair.literal()));
                }
            }
            // Cypher 允许回到同一点，同一条边在一条匹配路径中只能使用一次。
            if (!variable) for (int prior = 0; prior < edges.size(); prior++) {
                if (segmentClause(patterns, prior) == segmentClause(patterns, edges.size()))
                    filters.add("NOT (" + sameElement(schema, edges.get(prior), scan) + ")");
            }
            edges.add(scan);
        }
        if (variable) {
            long width = 2L * patterns.size() + (hasQuantifiers ? 1 : 0);
            for (var node : nodes)
                width += 1L + node.types().values().stream().mapToInt(mapping -> mapping.ids().size()).sum();
            for (int i = 0; i < edges.size(); i++) {
                if (edges.get(i).types().size() > 32)
                    throw new IllegalArgumentException("Frontier 单段最多允许 32 个不同关系类型，请缩小关系类型范围");
                width += patternEdges.get(i).hopRange() == null ? 1L + edges.get(i).types().values().stream().mapToInt(mapping -> mapping.ids().size()).sum() : 1L;
            }
            if (width > 2048)
                throw new IllegalArgumentException("Frontier 候选关系最多 2048 列，请缩小标签或关系类型范围");
        }
        conditions.paths(paths);
        paths.forEach((name, index) -> {
            var pattern = patterns.get(index);
            conditions.pathLength(name, pattern.syntax().edge().size());
            var pathEdges = new LinkedHashMap<String, Schema.Mapping>();
            var pathNodes = new LinkedHashMap<String, Schema.Mapping>();
            for (int node = pattern.nodeStart(); node < pattern.nodeStart() + pattern.syntax().node().size(); node++)
                pathNodes.putAll(nodes.get(node).types());
            for (int segment = pattern.segmentStart(); segment < pattern.segmentStart() + pattern.syntax().edge().size(); segment++)
                pathEdges.putAll(edges.get(segment).types());
            pathEdges.values().forEach(edge -> {
                pathNodes.put(edge.from(), schema.vertices().get(edge.from()));
                pathNodes.put(edge.to(), schema.vertices().get(edge.to()));
            });
            listPredicates.register("NODES(" + name + ")", new VariablePath.ListSource(VariablePath.ValueKind.PATH, index, true,
                    List.copyOf(pathNodes.keySet())), pathNodes);
            listPredicates.register("RELATIONSHIPS(" + name + ")", new VariablePath.ListSource(VariablePath.ValueKind.PATH, index, false,
                    List.copyOf(pathEdges.keySet())), pathEdges);
        });
        binding.variables().forEach((name, scan) -> {
            if (binding.relationshipLists().containsKey(scan))
                listPredicates.register(name, new VariablePath.ListSource(
                        VariablePath.ValueKind.EDGES, binding.relationshipLists().get(scan), false, List.copyOf(scan.types().keySet())), scan.types());
        });
        predicates.forEach(predicate -> filters.add("(" + conditions.predicate(predicate) + ")"));
        for (String path : paths.keySet())
            if (binding.variables().containsKey(path))
                throw new IllegalArgumentException("路径变量不能与点或边变量重名 " + path);
        var sharedNodes = new LinkedHashMap<Integer, Integer>();
        var sharedEdges = new LinkedHashMap<Integer, Integer>();
        for (var scan : binding.order()) {
            var prior = binding.prior(scan);
            if (prior == null) continue;
            if (!scan.edge()) {
                sharedNodes.put(nodes.indexOf(scan), nodes.indexOf(prior));
                filters.add(sameElement(schema, prior, scan));
            } else {
                if (binding.relationshipLists().containsKey(scan) != binding.relationshipLists().containsKey(prior))
                    throw new IllegalArgumentException("同一关系变量不能同时表示单边和关系列表");
                sharedEdges.put(edges.indexOf(scan), edges.indexOf(prior));
                filters.add(binding.relationshipLists().containsKey(scan)
                        ? "m.trail_" + binding.relationshipLists().get(prior) + " = m.trail_" + binding.relationshipLists().get(scan)
                        : sameElement(schema, prior, scan));
            }
        }
        // 先编译投影以登记实际需要的源列，再渲染扫描SQL；颠倒顺序会遗漏图对象或排序依赖。
        var output = ProjectionPlanner.plan(schema, query, limit,
                new ProjectionPlanner.Match(variable, patterns, nodes, edges, paths, traversalNodes, fixedTraversalEdges), binding, listPredicates);
        limit = output.limit();
        var match = new DorisQuerySql.Match(variable,
                patterns.stream().map(pattern -> new DorisQuerySql.Pattern(pattern.nodeStart(), pattern.segmentStart(), pattern.syntax().edge().size())).toList(),
                nodes, edges, directions, patternEdges.stream().map(edge -> edge.hopRange() != null).toList());
        var selection = new DorisQuerySql.Selection(query.distinct != null, output.aggregated(), output.projection(), output.groups(), output.order(), filters,
                conditions.parameters(), output.shape(), limit, output.skip());
        var rendered = DorisQuerySql.render(schema, match, selection, listPredicates);
        var resultPlan = rendered.plan();
        if (!variable) {
            if (anchoredSql) return new ReadQuery(new FixedPathSql(resultPlan, limits.timeoutMs()), output.columns());
            return new ReadQuery(resultPlan, output.columns(), batchableVertices(query, selection));
        }
        var segments = FrontierPlanner.segments(arguments, conditions.inputParameterCount(),
                new FrontierPlanner.Segments(patterns, patternNodes, patternEdges, edges, directions, ranges));
        var nodeTypes = nodes.stream().map(node -> List.copyOf(node.types().keySet())).toList();
        // 各模式分别构造种子，执行器再按共享变量合并；最终过滤/聚合仍由Doris候选回填SQL完成。
        var executionPatterns = patterns.stream().map(pattern -> new VariablePath.Pattern(pattern.nodeStart(), pattern.segmentStart(),
                pattern.syntax().node().size(), pattern.clause(), FrontierPlanner.seeds(schema, arguments, pattern.syntax(), predicates, limits))).toList();
        var execution = new VariablePath(schema, nodeTypes, segments, executionPatterns, sharedNodes, sharedEdges, rendered.listRules(), resultPlan,
                rendered.matchTable(), Map.copyOf(output.pathColumns()), limits, limit);
        return new ReadQuery(execution, output.columns());
    }

    /** 仅无筛选、无顺序或分页要求的顶点清单与按顶点计数可改变物理传输顺序。 */
    private static boolean batchableVertices(CypherParser.QueryContext query, DorisQuerySql.Selection selection) {
        if (query.limit != null || query.skip != null || !selection.order().isEmpty()
                || !selection.filters().isEmpty() || !selection.parameters().isEmpty()) return false;
        var columns = selection.shape().columns();
        if (!(columns.getFirst() instanceof ResultShape.Element vertex) || vertex.edge()) return false;
        if (columns.size() == 1) return selection.distinct();
        for (int i = 1; i < columns.size(); i++) {
            var function = query.item(i).expr().function;
            if (function == null || !"COUNT".equalsIgnoreCase(function.getText())) return false;
        }
        return selection.aggregated();
    }

    private static Map<String, Schema.Mapping> edgeTypes(Schema schema, CypherParser.EdgeContext edge) {
        return QueryBindings.relationTypes(schema, edge.label, edge.alternatives);
    }

    /** 只认映射身份键的完整等值条件，不把普通姓名等属性当作唯一定位。 */
    private static boolean identityAnchor(Schema schema, CypherParser.NodeContext node) {
        if (node.label == null) return false;
        var mapping = schema.vertices().get(node.label.getText());
        return mapping != null && mapping.ids().stream().allMatch(column -> node.pair().stream()
                .anyMatch(pair -> column.equals(mapping.properties().get(pair.name().getText()))));
    }
}
