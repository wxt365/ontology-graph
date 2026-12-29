package org.ontograph.planner;

import java.util.*;

import org.ontograph.executor.sql.KeySql;
import org.ontograph.metadata.Schema;

import static org.ontograph.metadata.Schema.ident;

/**
 * Doris扫描分支、原生键投影和身份联接SQL。仅接受已经绑定的映射，不解析Cypher或选择执行策略。
 * 扫描状态属于单次编译；字段和原生投影必须按调用顺序登记，再生成扫描SQL，不能重排或跨请求缓存。
 */
final class DorisScanSql {
    private DorisScanSql() {
    }

    /**
     * 单个扫描的分支数乘以每分支投影列数，限制UNION展开带来的SQL构造开销。
     * 131072是本组件保留的编译预算，不是Doris源表行数或服务端固定上限。
     */
    private static final int MAX_SCAN_PROJECTION_CELLS = 131_072;
    /** 最终结果展开后的列数预算，重复返回同一元素也分别占位；与扫描内部列数独立。 */
    static final int MAX_RESULT_PROJECTION_COLUMNS = 2_048;
    /** 单个扫描中不同“标签、物理列”组合的数量预算，重复引用复用同一原生投影。 */
    static final int MAX_NATIVE_PROJECTION_COLUMNS = 2_048;
    /** 点扫描的固定列为kind、mapped_label、gid。 */
    private static final int VERTEX_BASE_COLUMNS = 3;
    /** 边扫描在点固定列之外还包括方向、端点身份域和首个端点键分量。 */
    private static final int EDGE_BASE_COLUMNS = 8;

    enum Direction {OUT, IN, BOTH}

    // 每个模式位置有独立的表别名，只投影匹配、返回和排序所需的属性。
    record NativeField(String label, String column) {
    }

    /** 单次编译的投影登记器，采用对象身份；渲染之后只允许复用已登记字段。 */
    static final class Scan {
        private final String alias;
        private final Map<String, Schema.Mapping> types;
        private final Set<String> fields;
        private final boolean edge;
        // 两个索引只在nativeField中同步更新，对外仅提供只读视图。
        private final Map<String, NativeField> nativeFields;
        private final Map<NativeField, String> nativeAliases = new HashMap<>();
        private boolean rendered;

        Scan(String alias, Map<String, Schema.Mapping> types, Set<String> fields, boolean edge,
                Map<String, NativeField> nativeFields) {
            this.alias = alias;
            this.types = Collections.unmodifiableMap(new LinkedHashMap<>(types));
            this.fields = new LinkedHashSet<>(fields);
            this.edge = edge;
            this.nativeFields = new LinkedHashMap<>(nativeFields);
            this.nativeFields.forEach((name, field) -> nativeAliases.putIfAbsent(field, name));
        }

        String alias() { return alias; }
        Map<String, Schema.Mapping> types() { return types; }
        Set<String> fields() { return Collections.unmodifiableSet(fields); }
        boolean edge() { return edge; }
        Map<String, NativeField> nativeFields() { return Collections.unmodifiableMap(nativeFields); }

        /** 列表成员允许缺失属性，此时生成NULL；普通属性入口仍检查映射。 */
        String nullableProperty(String key) {
            if (!fields.contains(key)) {
                requireRegistration();
                fields.add(key);
            }
            return alias + "." + ident("p_" + key);
        }

        private void requireRegistration() {
            if (rendered) throw new IllegalStateException("扫描已经渲染，不能登记新的投影字段");
        }

        private String nativeField(String label, String column) {
            var field = new NativeField(label, column);
            // 同一列只在同一标签和扫描内复用，避免异构类型被合并。
            String existing = nativeAliases.get(field);
            if (existing != null) return existing;
            requireRegistration();
            if (nativeFields.size() >= MAX_NATIVE_PROJECTION_COLUMNS)
                throw new IllegalArgumentException("图元素原生投影最多 " + MAX_NATIVE_PROJECTION_COLUMNS + " 列");
            String name = "obj_" + nativeFields.size();
            if (nativeFields.containsKey(name)) throw new IllegalStateException("原生投影别名冲突");
            nativeFields.put(name, field);
            nativeAliases.put(field, name);
            return name;
        }

        String property(String key) {
            if (types.values().stream().noneMatch(m -> m.properties().containsKey(key)))
                throw new IllegalArgumentException("映射中没有属性 " + key);
            return nullableProperty(key);
        }

        String source(Schema schema, Direction direction) {
            rendered = true;
            // 标签分列会形成“分支数 × 投影列数”的矩阵，限制编译展开规模，避免小输入生成巨量 SQL。
            long branchesCount = (long) types.size() * (direction == Direction.BOTH ? 2 : 1);
            long columnsCount = (edge ? EDGE_BASE_COLUMNS : VERTEX_BASE_COLUMNS)
                    + (long) fields.size() + nativeFields.size();
            if (branchesCount * columnsCount > MAX_SCAN_PROJECTION_CELLS)
                throw new IllegalArgumentException("Doris 扫描展开最多 " + MAX_SCAN_PROJECTION_CELLS
                        + " 个投影单元格，请缩小标签或属性范围");
            var branches = new ArrayList<String>();
            types.forEach((label, mapping) -> {
                branches.add(branch(schema, label, mapping, direction == Direction.IN, false));
                // 无向边展开成正反两个分支，便于后续仍用等值条件联接。
                if (direction == Direction.BOTH)
                    branches.add(branch(schema, label, mapping, true, true));
            });
            if (branches.isEmpty() && edge) {
                var empty = new ArrayList<>(List.of("'' AS kind", "'' AS mapped_label", "NULL AS gid", "0 AS reversed",
                        "'' AS src_kind", "'' AS dst_kind", "NULL AS src_id", "NULL AS dst_id"));
                fields.forEach(field -> empty.add("NULL AS " + ident("p_" + field)));
                nativeFields.keySet().forEach(field -> empty.add("NULL AS " + ident(field)));
                branches.add("SELECT " + String.join(",", empty) + " WHERE 1=0");
            }
            return "(" + String.join(" UNION ALL ", branches) + ") " + alias;
        }

        private String branch(Schema schema, String label, Schema.Mapping mapping, boolean reverse, boolean omitLoops) {
            String kind = edge ? label : schema.identityLabel(label);
            var columns = new ArrayList<>(List.of("'" + kind + "' AS kind", "'" + label + "' AS mapped_label",
                    ident(mapping.ids().getFirst()) + " AS gid"));
            String predicate = KeySql.present(KeySql.columns("", mapping.ids()));
            if (edge) {
                columns.add((reverse ? "1" : "0") + " AS reversed");
                String fromKind = schema.identityLabel(mapping.from());
                String toKind = schema.identityLabel(mapping.to());
                columns.add("'" + (reverse ? toKind : fromKind) + "' AS src_kind");
                columns.add("'" + (reverse ? fromKind : toKind) + "' AS dst_kind");
                columns.add(ident((reverse ? mapping.targets() : mapping.sources()).getFirst()) + " AS src_id");
                columns.add(ident((reverse ? mapping.sources() : mapping.targets()).getFirst()) + " AS dst_id");
                // 无向自环只匹配一次。不同标签下的同值 ID 仍表示不同顶点。
                if (omitLoops && fromKind.equals(toKind))
                    predicate += " AND " + KeySql.different(KeySql.columns("", mapping.sources()), KeySql.columns("", mapping.targets()));
                // 无标签或主标签端点仍须满足边声明的子标签成员约束，与 Frontier 邻接查询一致。
                if (!mapping.from().equals(fromKind)) {
                    var member = schema.vertices().get(mapping.from());
                    predicate += " AND " + memberPredicate(mapping, member, mapping.sources());
                }
                if (!mapping.to().equals(toKind)) {
                    var member = schema.vertices().get(mapping.to());
                    predicate += " AND " + memberPredicate(mapping, member, mapping.targets());
                }
            }
            for (String field : fields) {
                String column = mapping.properties().get(field);
                // 同一模式位置可匹配多个标签，某个标签缺少此属性时补空值。
                columns.add((column == null ? "NULL" : ident(column)) + " AS " + ident("p_" + field));
            }
            // 整个元素返回时按标签分列，其他标签补 NULL，避免 UNION 将异构属性强制转换为同一类型。
            nativeFields.forEach((alias, field) -> columns.add((label.equals(field.label) ? ident(field.column) : "NULL")
                    + " AS " + ident(alias)));
            return "SELECT " + String.join(", ", columns) + " FROM " + mapping.source().sql()
                    + " __ontograph_source WHERE " + predicate;
        }

        private static String memberPredicate(Schema.Mapping mapping, Schema.Mapping member, List<String> columns) {
            if (columns.size() == 1) return ident(columns.getFirst()) + " IN (SELECT " + ident(member.ids().getFirst())
                    + " FROM " + member.source().sql() + ")";
            String alias = "__ontograph_member";
            while (alias.equalsIgnoreCase(mapping.table())) alias += "_";
            return "EXISTS (SELECT 1 FROM " + member.source().sql() + " " + alias + " WHERE "
                    + KeySql.equal(KeySql.columns("__ontograph_source", columns), KeySql.columns(alias, member.ids())) + ")";
        }
    }

    /**
     * 仅在相同身份域内比较原生键，不将异构 ID 先 UNION 成公共类型。
     */
    static String sameElement(Schema schema, Scan a, Scan b) {
        var choices = new ArrayList<String>();
        a.types.forEach((left, lm) -> b.types.forEach((right, rm) -> {
            String leftKind = a.edge ? left : schema.identityLabel(left), rightKind = b.edge ? right : schema.identityLabel(right);
            if (leftKind.equals(rightKind)) choices.add("(" + a.alias + ".mapped_label = '" + left + "' AND "
                    + b.alias + ".mapped_label = '" + right + "' AND " + KeySql.equal(nativeKeys(a, left, lm.ids()), nativeKeys(b, right, rm.ids())) + ")");
        }));
        return choices.isEmpty() ? "1=0" : "(" + String.join(" OR ", choices) + ")";
    }

    /**
     * 短固定模式在一条 SQL 内完成原生端点连接；无向展开保留其原始方向选择。
     */
    static String typedEndpoint(Schema schema, Scan node, Scan edge, Direction direction, boolean start) {
        String normalized = normalizedEndpoint(schema, node, edge, direction, start);
        if (normalized != null) return normalized;
        var choices = new ArrayList<String>();
        edge.types.forEach((label, mapping) -> {
            for (boolean reverse : List.of(false, true)) {
                if (direction == Direction.OUT && reverse || direction == Direction.IN && !reverse) continue;
                boolean source = start != reverse;
                String kind = schema.identityLabel(source ? mapping.from() : mapping.to());
                var edgeKey = nativeKeys(edge, label, source ? mapping.sources() : mapping.targets());
                node.types.forEach((type, vertex) -> {
                    if (schema.identityLabel(type).equals(kind))
                        choices.add("(" + edge.alias + ".mapped_label = '" + label
                                + "' AND " + edge.alias + ".reversed = " + (reverse ? "1" : "0") + " AND " + node.alias + ".mapped_label = '" + type
                                + "' AND " + KeySql.equal(nativeKeys(node, type, vertex.ids()), edgeKey) + ")");
                });
            }
        });
        if (choices.isEmpty()) return "1=0";
        String original = String.join(" OR ", choices);
        String hashKeys = mixedEndpointHashKeys(schema, node, edge, direction, start);
        return hashKeys == null ? original : hashKeys + " AND (" + original + ")";
    }

    /**
     * 多关系的方向OR不能直接形成等值连接。为每个身份域分别提供一列原生键，
     * 非本域两侧均为NULL，用Doris的NULL安全等值连接避免退化为全量Nested Loop。
     * 不同身份域不进入同一个CASE，不把异构键转换为公共数值或字符串；原分支条件仍保留。
     * 首批只覆盖无身份别名的单分量键，复合键及别名继续使用原生分支规则。
     */
    private static String mixedEndpointHashKeys(Schema schema, Scan node, Scan edge,
                                               Direction direction, boolean start) {
        if (edge.types.size() < 2 || !schema.identityLabels().isEmpty()
                || node.types.values().stream().anyMatch(mapping -> mapping.ids().size() != 1)
                || edge.types.values().stream().anyMatch(mapping -> mapping.sources().size() != 1
                        || mapping.targets().size() != 1)) return null;
        var keys = new ArrayList<String>();
        keys.add(node.alias + ".kind = " + edge.alias + (start ? ".src_kind" : ".dst_kind"));
        for (var vertex : node.types.entrySet()) {
            String identity = vertex.getKey();
            var branches = new ArrayList<String>();
            for (var relation : edge.types.entrySet()) {
                var mapping = relation.getValue();
                for (boolean reverse : List.of(false, true)) {
                    if (direction == Direction.OUT && reverse || direction == Direction.IN && !reverse) continue;
                    boolean source = start != reverse;
                    if (!identity.equals(source ? mapping.from() : mapping.to())) continue;
                    String field = nativeKeys(edge, relation.getKey(), source ? mapping.sources() : mapping.targets()).getFirst();
                    branches.add("WHEN " + edge.alias + ".mapped_label = '" + relation.getKey()
                            + "' AND " + edge.alias + ".reversed = " + (reverse ? "1" : "0") + " THEN " + field);
                }
            }
            String right = branches.isEmpty() ? "NULL" : "CASE " + String.join(" ", branches) + " ELSE NULL END";
            String left = nativeKeys(node, identity, vertex.getValue().ids()).getFirst();
            keys.add(left + " <=> " + right);
        }
        return String.join(" AND ", keys);
    }

    /**
     * 同一身份域的单键无向边已在扫描分支中交换src_id/dst_id，可直接使用等值连接。
     * 避免方向OR阻碍Doris提取等值连接键；多关系类型、多分量及异构端点仍按原生分列连接，
     * 不能把不同类型的身份键UNION到公共端点列后比较。
     */
    private static String normalizedEndpoint(Schema schema, Scan node, Scan edge, Direction direction,
                                             boolean start) {
        if (direction != Direction.BOTH || edge.types.size() != 1) return null;
        var entry = edge.types.entrySet().iterator().next();
        var mapping = entry.getValue();
        String kind = schema.identityLabel(mapping.from());
        if (mapping.sources().size() != 1 || mapping.targets().size() != 1
                || !kind.equals(schema.identityLabel(mapping.to()))) return null;
        var members = node.types.entrySet().stream()
                .filter(vertex -> kind.equals(schema.identityLabel(vertex.getKey())))
                .toList();
        if (members.size() != 1 || members.getFirst().getValue().ids().size() != 1) return null;
        var member = members.getFirst();
        String key = nativeKeys(node, member.getKey(), member.getValue().ids()).getFirst();
        return "(" + edge.alias + ".mapped_label = '" + entry.getKey() + "' AND "
                + node.alias + ".mapped_label = '" + member.getKey() + "' AND "
                + key + " = " + edge.alias + (start ? ".src_id" : ".dst_id") + ")";
    }

    /**
     * 各类型先无损转成字符串，再拼接身份标签；用于单 SQL 中的复合路径 DISTINCT。
     */
    static String elementToken(Schema schema, Scan scan) {
        var choices = new ArrayList<String>();
        scan.types.forEach((label, mapping) -> choices.add("WHEN " + scan.alias + ".mapped_label = '" + label
                + "' THEN CONCAT('" + (scan.edge ? label : schema.identityLabel(label)) + ":'," + KeySql.encode(nativeKeys(scan, label, mapping.ids())) + ")"));
        return choices.isEmpty() ? "NULL" : "CASE " + String.join(" ", choices) + " END";
    }

    static void nativeColumn(Scan scan, String label, String column, List<String> projection) {
        if (projection.size() >= MAX_RESULT_PROJECTION_COLUMNS)
            throw new IllegalArgumentException("返回属性过多，Doris 扁平投影最多 "
                    + MAX_RESULT_PROJECTION_COLUMNS + " 列");
        String alias = scan.nativeField(label, column);
        projection.add(scan.alias + "." + ident(alias));
    }

    static List<String> nativeKeys(Scan scan, String label, List<String> columns) {
        return columns.stream().map(column -> scan.alias + "." + ident(scan.nativeField(label, column))).toList();
    }

    /**
     * 单键保留历史候选列名，多键按映射顺序展开。
     */
    static List<String> keyFields(String alias, String base, int width) {
        var fields = new ArrayList<String>();
        for (int part = 0; part < width; part++) fields.add(alias + "." + KeySql.field(base, part, width));
        return fields;
    }

}
