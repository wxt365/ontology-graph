package org.ontograph.planner;

import java.util.*;

import org.ontograph.metadata.Schema;
import org.ontograph.parser.CypherParser;

import static org.ontograph.metadata.Schema.ident;
import static org.ontograph.planner.DorisScanSql.Scan;

/**
 * 单次编译的变量绑定、量词局部作用域和映射依赖。计划装配只能观察绑定，不能改写变量或身份索引。
 * Scan含可变投影集合，重复变量和关系列表必须保留IdentityHashMap语义，不能替换为普通Map或复制键。
 */
final class QueryBindings {
    private final boolean collectDependencies;
    private final Map<String, Scan> variables = new HashMap<>();
    private final Map<Scan, Scan> repeatedScans = new IdentityHashMap<>();
    private final Set<Scan> returnedElements = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, Set<String>> referencedVertices = new LinkedHashMap<>(), referencedEdges = new LinkedHashMap<>();
    private final List<Scan> bindingOrder = new ArrayList<>();
    private final Map<Scan, Integer> relationshipLists = new IdentityHashMap<>();
    private final Map<String, Scan> variablesView = Collections.unmodifiableMap(variables);
    private final List<Scan> orderView = Collections.unmodifiableList(bindingOrder);
    private final Map<Scan, Integer> relationshipListsView = Collections.unmodifiableMap(relationshipLists);
    private String localName;
    private Scan localScan;

    QueryBindings(boolean collectDependencies) {
        this.collectDependencies = collectDependencies;
    }

    // 只读视图保留原遍历顺序和身份比较；Scan本身仍由本次编译登记所需投影。
    Map<String, Scan> variables() {
        return variablesView;
    }

    List<Scan> order() {
        return orderView;
    }

    Scan prior(Scan scan) {
        return repeatedScans.get(scan);
    }

    Map<Scan, Integer> relationshipLists() {
        return relationshipListsView;
    }

    void relationshipList(Scan scan, int segment) {
        relationshipLists.put(scan, segment);
    }

    void returned(Scan scan) {
        if (collectDependencies) returnedElements.add(scan);
    }

    String localName() {
        return localName;
    }

    Scan localScan() {
        return localScan;
    }

    void local(String name, Scan scan) {
        localName = name;
        localScan = scan;
    }

    // 调用方的finally恢复全局名称；即使量词谓词编译失败，也不能泄漏局部变量。
    void clearLocal() {
        localName = null;
        localScan = null;
    }

    void reference(boolean edge, Map<String, Schema.Mapping> types, Collection<String> fields, boolean whole) {
        if (!collectDependencies) return;
        types.forEach((label, mapping) -> {
            var properties = (edge ? referencedEdges : referencedVertices).computeIfAbsent(label, key -> new TreeSet<>());
            if (whole) properties.addAll(mapping.properties().keySet());
            else properties.addAll(fields);
        });
    }

    Schema dependencies(Schema schema, Collection<Scan> locals) {
        for (var scan : bindingOrder)
            reference(scan.edge(), scan.types(), scan.fields(), returnedElements.contains(scan));
        for (var scan : locals) reference(scan.edge(), scan.types(), scan.fields(), false);
        // 邻接和身份判断还会读取边端点以及共享身份主标签，不能漏记这些依赖。
        for (String label : referencedEdges.keySet()) {
            var edge = schema.edges().get(label);
            referencedVertices.computeIfAbsent(edge.from(), key -> new TreeSet<>());
            referencedVertices.computeIfAbsent(edge.to(), key -> new TreeSet<>());
        }
        var identities = new TreeMap<String, String>();
        for (String label : List.copyOf(referencedVertices.keySet()))
            if (schema.identityLabels().containsKey(label)) {
                String parent = schema.identityLabel(label);
                identities.put(label, parent);
                referencedVertices.computeIfAbsent(parent, key -> new TreeSet<>());
            }
        return new Schema(bindingMappings(schema.vertices(), referencedVertices), bindingMappings(schema.edges(), referencedEdges), identities);
    }

    private static Map<String, Schema.Mapping> bindingMappings(Map<String, Schema.Mapping> mappings, Map<String, Set<String>> references) {
        var result = new TreeMap<String, Schema.Mapping>();
        references.forEach((label, fields) -> {
            var mapping = mappings.get(label);
            var properties = new TreeMap<String, String>();
            // 异构分支缺失属性时也记录 null，以便新增该属性后检测口径变化。
            fields.forEach(field -> properties.put(field, mapping.properties().get(field)));
            result.put(label, new Schema.Mapping(mapping.table(), null, mapping.from(), mapping.to(), null, null, properties,
                    mapping.ids(), mapping.sources().isEmpty() ? null : mapping.sources(), mapping.targets().isEmpty() ? null : mapping.targets(),
                    mapping.catalog(), mapping.database()));
        });
        return result;
    }

    static void validateVisible(org.antlr.v4.runtime.tree.ParseTree tree, Set<String> visible) {
        if (tree instanceof CypherParser.QuantifiedPredicateContext quantified) {
            var source = quantified.listSource();
            String name = (source.variable == null ? source.path : source.variable).getText();
            if (!visible.contains(name)) throw new IllegalArgumentException("列表引用了尚未定义的变量 " + name);
            var inner = new HashSet<>(visible);
            inner.add(quantified.local.getText());
            validateVisible(quantified.predicate(), inner);
            return;
        }
        if (tree instanceof CypherParser.PredicateValueContext value && value.path != null && !visible.contains(value.path.getText()))
            throw new IllegalArgumentException("length 引用了尚未定义的路径 " + value.path.getText());
        if (tree instanceof CypherParser.PropContext prop && !visible.contains(prop.var.getText()))
            throw new IllegalArgumentException("WHERE 引用了尚未定义的变量 " + prop.var.getText());
        for (int i = 0; i < tree.getChildCount(); i++) validateVisible(tree.getChild(i), visible);
    }

    static Map<String, Schema.Mapping> relationTypes(Schema schema, CypherParser.NameContext first,
                                                     List<CypherParser.NameContext> alternatives) {
        if (first == null) return schema.edges();
        var labels = new ArrayList<CypherParser.NameContext>();
        labels.add(first);
        labels.addAll(alternatives);
        var types = new LinkedHashMap<String, Schema.Mapping>();
        for (var label : labels) {
            var mapping = schema.edges().get(label.getText());
            if (mapping == null) throw new IllegalArgumentException("未定义的关系标签 " + label.getText());
            types.putIfAbsent(label.getText(), mapping);
        }
        if (types.size() > 32) throw new IllegalArgumentException("单段最多允许 32 个不同关系类型");
        return types;
    }

    Scan bind(String alias, CypherParser.NameContext var, CypherParser.NameContext label, Map<String, Schema.Mapping> types, boolean edge) {
        if (label != null) {
            String name = label.getText();
            if (!types.containsKey(name)) throw new IllegalArgumentException("未定义的标签 " + name);
            types = Map.of(name, types.get(name));
        }
        Scan scan = new Scan(alias, types, new LinkedHashSet<>(), edge, new LinkedHashMap<>());
        bindingOrder.add(scan);
        if (var != null) {
            var prior = variables.putIfAbsent(var.getText(), scan);
            if (prior != null) {
                if (prior.edge() != edge)
                    throw new IllegalArgumentException("同一变量不能同时表示点和关系 " + var.getText());
                repeatedScans.put(scan, prior);
            }
        }
        return scan;
    }

    Scan variable(CypherParser.NameContext name) {
        Scan scan = variables.get(name.getText());
        if (scan == null) throw new IllegalArgumentException("未定义的变量 " + name.getText());
        return scan;
    }

    String property(CypherParser.PropContext prop) {
        if (localScan != null && prop.var.getText().equals(localName)) {
            // 列表中某种类型未声明属性时值为 null，不能将缺失属性视为 0 或忽略该成员。
            return localScan.nullableProperty(prop.key.getText());
        }
        var scan = variable(prop.var);
        if (relationshipLists.containsKey(scan))
            throw new IllegalArgumentException("变长关系变量是列表，不能直接读取属性；逐边等值条件请写在关系模式内");
        if (scan.types().values().stream().noneMatch(mapping -> mapping.properties().containsKey(prop.key.getText()))) {
            // 共享身份的后续标签可以声明首个标签没有的属性；仍由该标签的源表读取。
            for (var candidate : bindingOrder)
                if (repeatedScans.get(candidate) == scan
                        && candidate.types().values().stream().anyMatch(mapping -> mapping.properties().containsKey(prop.key.getText())))
                    return candidate.property(prop.key.getText());
        }
        return scan.property(prop.key.getText());
    }

}
