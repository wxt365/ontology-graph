package org.ontograph.planner;

import java.util.*;

import org.ontograph.parser.CypherParser;

import static org.ontograph.planner.Compiler.pathField;
import static org.ontograph.planner.DorisScanSql.*;
import static org.ontograph.planner.QueryParameters.MAX_PARAMETERS;

/**
 * 单次普通查询或种子查询的谓词编译及参数预算，复用相同的比较和列表绑定语义。
 * 局部量词仍通过同一 QueryBindings 进入/退出作用域；不执行SQL或跨请求保存状态。
 */
final class QueryPredicates {
    /**
     * 单条查询最多登记32个ALL/ANY/NONE/SINGLE表达式，不是列表成员数或路径跳数。
     * 每个量词会生成独立的真值汇总查询及结果联接，即使列表来源相同也分别计数。
     * 32沿用现有编译护栏，尚无16/32/64的对比实验依据，不是Doris硬限制或已验证的最优值。
     * 如需调整，应结合生成SQL规模、Doris规划/执行开销及并发负载验证；本次不改变允许范围。
     */
    private static final int MAX_LIST_QUANTIFIERS = 32;

    private final QueryParameters arguments;
    private final QueryBindings binding;
    private final ListPredicatePlanner listPredicates;
    private final List<Object> parameters = new ArrayList<>();
    private final List<Object> parameterView = Collections.unmodifiableList(parameters);
    private final Map<String, Integer> pathIndices = new LinkedHashMap<>();
    private final Map<String, Integer> pathLengths = new LinkedHashMap<>();
    private boolean frontier;

    QueryPredicates(QueryParameters arguments, QueryBindings binding, ListPredicatePlanner listPredicates) {
        this.arguments = arguments;
        this.binding = binding;
        this.listPredicates = listPredicates;
    }

    List<Object> parameters() {
        return parameterView;
    }

    void frontier(boolean enabled) {
        frontier = enabled;
    }

    void paths(Map<String, Integer> indices) {
        pathIndices.putAll(indices);
    }

    void pathLength(String name, int length) {
        pathLengths.put(name, length);
    }

    void parameter(Object value) {
        if (inputParameterCount() >= MAX_PARAMETERS)
            throw new IllegalArgumentException("查询绑定值最多允许 " + MAX_PARAMETERS + " 个");
        parameters.add(value);
    }

    int inputParameterCount() {
        return parameters.size() + listPredicates.parameterCount();
    }

    String predicate(CypherParser.PredicateContext expression) {
        var alternatives = new ArrayList<String>();
        for (var conjunction : expression.disjunction().conjunction()) {
            var terms = new ArrayList<String>();
            for (var negation : conjunction.negation()) {
                var atom = negation.predicateAtom();
                String term = atom(atom);
                // 直接消去偶数次 NOT，避免长 NOT 链生成递归解析或庞大 SQL。
                terms.add(negation.notOps.size() % 2 == 0 ? term : "NOT (" + term + ")");
            }
            alternatives.add(String.join(" AND ", terms));
        }
        return String.join(" OR ", alternatives);
    }

    String atom(CypherParser.PredicateAtomContext atom) {
        if (atom.predicate() != null) return "(" + predicate(atom.predicate()) + ")";
        if (atom.quantifiedPredicate() != null) return quantified(atom.quantifiedPredicate());
        if (atom.truth != null) return atom.truth.getText().toUpperCase(Locale.ROOT);
        return comparison(atom.comparison());
    }

    private String predicateValue(CypherParser.PredicateValueContext value) {
        if (value.prop() != null) return binding.property(value.prop());
        String name = value.path.getText();
        Integer path = pathIndices.get(name);
        if (path == null || name.equals(this.binding.localName()))
            throw new IllegalArgumentException("length 必须引用已定义的路径变量");
        return frontier ? "m." + pathField("hops", path) : "CAST(" + pathLengths.get(name) + " AS INT)";
    }

    private String quantified(CypherParser.QuantifiedPredicateContext expression) {
        if (this.binding.localScan() != null) throw new IllegalArgumentException("当前不支持嵌套列表量词");
        if (listPredicates.size() >= MAX_LIST_QUANTIFIERS)
            throw new IllegalArgumentException("列表量词最多允许 " + MAX_LIST_QUANTIFIERS + " 个");
        var source = expression.listSource();
        String key = source.variable != null ? source.variable.getText()
                : source.function.getText().toUpperCase(Locale.ROOT) + "(" + source.path.getText() + ")";
        var binding = listPredicates.source(key);
        if (binding == null)
            throw new IllegalArgumentException("列表来源必须是变长关系列表或 nodes/relationships(path)");
        int index = listPredicates.size();
        this.binding.local(expression.local.getText(), new Scan("l" + index, binding.types(), new LinkedHashSet<>(), !binding.source().vertices(), new LinkedHashMap<>()));
        int first = parameters.size();
        try {
            String test = predicate(expression.predicate());
            // 成员真值 SQL 独立绑定；移出最终 WHERE 序列后仍参与全查询的输入预算。
            var values = List.copyOf(parameters.subList(first, parameters.size()));
            parameters.subList(first, parameters.size()).clear();
            listPredicates.add(expression.quantifier.getText().toUpperCase(Locale.ROOT), binding.source(), this.binding.localScan(), test, values);
        } finally {
            this.binding.clearLocal();
        }
        return "q" + index + ".value";
    }

    private String comparison(CypherParser.ComparisonContext condition) {
        String field = predicateValue(condition.left);
        if (condition.op != null) {
            if (condition.right != null)
                return field + " " + condition.op.getText() + " " + predicateValue(condition.right);
            parameter(arguments.literal(condition.literal()));
            return field + " " + condition.op.getText() + " ?";
        }
        if (condition.collection() == null) return field + (condition.notNull == null ? " IS NULL" : " IS NOT NULL");
        var collection = condition.collection();
        List<?> values;
        if (collection.PARAM() != null) {
            Object argument = arguments.get(collection.PARAM().getText().substring(1));
            if (!(argument instanceof List<?> list))
                throw new IllegalArgumentException("IN 参数必须是一维数值/字符串列表");
            values = list;
        } else values = collection.literal().stream().map(arguments::literal).toList();
        if (values.size() > arguments.maxListValues())
            throw new IllegalArgumentException("IN 列表最多允许 " + arguments.maxListValues() + " 个值");
        if (values.isEmpty()) return "1 = 0";
        values.forEach(this::parameter);
        return field + " IN (" + String.join(",", Collections.nCopies(values.size(), "?")) + ")";
    }
}
