package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/** 局部分析只投影原生身份键；集合去重、成员筛选和相似度交集在Doris执行。 */
public final class LocalGraphSql {
    private LocalGraphSql() {}

    public static Compiler.Plan vertices(Schema schema, ElementLookup.Target target, List<Object> keys) throws SQLException {
        var mapping = schema.vertices().get(target.label());
        var ids = KeySql.columns("v", mapping.ids());
        var parameters = new ArrayList<Object>();
        String sql = "SELECT DISTINCT " + String.join(",", ids) + " FROM " + ident(mapping.table()) + " v WHERE "
                + KeySql.in(ids, keys, parameters) + " AND " + member(schema, target.label(), ids, "m")
                + " LIMIT " + (keys.size() + 1);
        return plan(sql, parameters, new ResultShape.Key(ids.size()));
    }

    /** 每个邻居主身份域单独聚合，避免异构ID类型被UNION隐式转换。 */
    public static Compiler.Plan similarity(Schema schema, String leftIdentity, Object left,
                                           String rightIdentity, Object right, String domain,
                                           String direction, int maxNeighbors) throws SQLException {
        var parameters = new ArrayList<Object>();
        String ln = neighbors(schema, leftIdentity, left, domain, direction, maxNeighbors, parameters);
        String rn = neighbors(schema, rightIdentity, right, domain, direction, maxNeighbors, parameters);
        int width = schema.vertices().get(domain).ids().size();
        var a = new ArrayList<String>();
        var b = new ArrayList<String>();
        for (int i = 0; i < width; i++) { a.add("l.k" + i); b.add("r.k" + i); }
        String sql = "WITH ln AS (" + ln + "), rn AS (" + rn + ") SELECT "
                + "(SELECT COUNT(*) FROM ln), (SELECT COUNT(*) FROM rn), "
                + "(SELECT COUNT(*) FROM ln l JOIN rn r ON " + KeySql.equal(a, b) + ")";
        return plan(sql, parameters, new ResultShape.Scalar(), new ResultShape.Scalar(), new ResultShape.Scalar());
    }

    private static String neighbors(Schema schema, String identity, Object key, String domain,
                                    String direction, int max, List<Object> parameters) throws SQLException {
        var parts = new ArrayList<String>();
        for (var edge : schema.edges().values()) {
            if (!direction.equals("IN") && schema.identityLabel(edge.from()).equals(identity)
                    && schema.identityLabel(edge.to()).equals(domain))
                parts.add(neighborPart(schema, edge, false, key, parameters));
            if (!direction.equals("OUT") && schema.identityLabel(edge.to()).equals(identity)
                    && schema.identityLabel(edge.from()).equals(domain))
                parts.add(neighborPart(schema, edge, true, key, parameters));
        }
        if (parts.isEmpty()) {
            var mapping = schema.vertices().get(domain);
            parts.add("SELECT " + projection(KeySql.columns("z", mapping.ids())) + " FROM "
                    + ident(mapping.table()) + " z WHERE 1=0");
        }
        // UNION默认DISTINCT；外层再去重，覆盖单分支和平行边。
        int width = schema.vertices().get(domain).ids().size();
        var names = new ArrayList<String>();
        for (int i = 0; i < width; i++) names.add("k" + i);
        return "SELECT DISTINCT " + String.join(",", names) + " FROM (" + String.join(" UNION ", parts)
                + ") n LIMIT " + (max + 1);
    }

    private static String neighborPart(Schema schema, Schema.Mapping edge, boolean reverse, Object key,
                                       List<Object> parameters) throws SQLException {
        var from = KeySql.columns("e", reverse ? edge.targets() : edge.sources());
        var to = KeySql.columns("e", reverse ? edge.sources() : edge.targets());
        return "SELECT " + projection(to) + " FROM " + ident(edge.table()) + " e WHERE "
                + KeySql.in(from, List.of(key), parameters)
                + " AND " + KeySql.present(KeySql.columns("e", edge.ids()))
                + " AND " + member(schema, reverse ? edge.to() : edge.from(), from, "s")
                + " AND " + member(schema, reverse ? edge.from() : edge.to(), to, "t");
    }

    public static Compiler.Plan edges(Schema schema, String type, List<Object> sources, List<Object> targets,
                                      int remaining) throws SQLException {
        var edge = schema.edges().get(type);
        var ids = KeySql.columns("e", edge.ids());
        var from = KeySql.columns("e", edge.sources());
        var to = KeySql.columns("e", edge.targets());
        var columns = new ArrayList<String>(ids);
        columns.addAll(from); columns.addAll(to);
        var parameters = new ArrayList<Object>();
        String sql = "SELECT DISTINCT " + String.join(",", columns) + " FROM " + ident(edge.table()) + " e WHERE "
                + KeySql.in(from, sources, parameters) + " AND " + KeySql.in(to, targets, parameters)
                + " AND " + KeySql.present(ids)
                + " AND " + member(schema, edge.from(), from, "s")
                + " AND " + member(schema, edge.to(), to, "t") + " LIMIT " + (remaining + 1);
        return plan(sql, parameters, new ResultShape.Key(ids.size()),
                new ResultShape.Key(from.size()), new ResultShape.Key(to.size()));
    }

    private static String projection(List<String> columns) {
        var result = new ArrayList<String>();
        for (int i = 0; i < columns.size(); i++) result.add(columns.get(i) + " AS k" + i);
        return String.join(",", result);
    }

    private static Compiler.Plan plan(String sql, List<Object> parameters, ResultShape.Column... columns) {
        return new Compiler.Plan(sql, List.copyOf(parameters), new ResultShape(List.of(columns)));
    }

    private static String member(Schema schema, String label, List<String> keys, String alias) {
        String result = exists(schema.vertices().get(label), keys, alias);
        String identity = schema.identityLabel(label);
        if (!identity.equals(label)) result += " AND " + exists(schema.vertices().get(identity), keys, alias + "p");
        return "(" + result + ")";
    }

    private static String exists(Schema.Mapping mapping, List<String> keys, String alias) {
        return "EXISTS (SELECT 1 FROM " + ident(mapping.table()) + " " + alias + " WHERE "
                + KeySql.equal(KeySql.columns(alias, mapping.ids()), keys) + ")";
    }
}
