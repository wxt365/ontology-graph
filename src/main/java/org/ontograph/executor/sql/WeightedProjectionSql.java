package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/** 按关系身份域加载带权输入，Doris先排除悬空边和缺少主身份的子标签成员。 */
public final class WeightedProjectionSql {
    private WeightedProjectionSql() {}

    public static Compiler.Plan vertices(Schema schema, String label, int maximum) {
        var vertex = schema.vertices().get(label);
        var keys = KeySql.columns("v", vertex.ids());
        String filter = KeySql.present(keys);
        if (!schema.identityLabel(label).equals(label))
            filter += " AND " + exists(schema.vertices().get(schema.identityLabel(label)), keys, "p");
        return elements(schema, label, vertex, false, keys, filter, maximum);
    }

    public static Compiler.Plan edges(Schema schema, String label, int maximum) {
        var edge = schema.edges().get(label);
        var ids = KeySql.columns("v", edge.ids());
        var from = KeySql.columns("v", edge.sources());
        var to = KeySql.columns("v", edge.targets());
        var fields = new ArrayList<>(ids);
        fields.addAll(from);
        fields.addAll(to);
        String filter = KeySql.present(ids) + " AND " + member(schema, edge.from(), from, "s")
                + " AND " + member(schema, edge.to(), to, "t");
        return elements(schema, label, edge, true, fields, filter, maximum);
    }

    private static Compiler.Plan elements(Schema schema, String label, Schema.Mapping mapping,
                                          boolean edge, List<String> keys, String filter, int maximum) {
        // 键、真实端点、全部返回属性共同去重，同身份不同内容仍交给上层检查。
        ident(label);
        var fields = new ArrayList<>(keys);
        fields.addAll(KeySql.columns("v", List.copyOf(mapping.properties().values())));
        String sql = "SELECT DISTINCT '" + label + "'," + String.join(",", fields)
                + " FROM " + ident(mapping.table()) + " v WHERE " + filter + " LIMIT " + (maximum + 1);
        var element = new ResultShape.Element(schema, edge, List.of(new ResultShape.ElementType(label, mapping)));
        return new Compiler.Plan(sql, List.of(), new ResultShape(List.of(element)));
    }

    /** 端点显式指定额外子标签时只探测该键，不能因同主身份就推断成员存在。 */
    public static Compiler.Plan contains(Schema.Mapping mapping, Object key) throws SQLException {
        var parameters = new ArrayList<Object>();
        String sql = "SELECT 1 FROM " + ident(mapping.table()) + " WHERE "
                + KeySql.in(KeySql.columns("", mapping.ids()), List.of(key), parameters) + " LIMIT 1";
        return new Compiler.Plan(sql, parameters, new ResultShape(List.of(new ResultShape.Scalar())));
    }

    private static String member(Schema schema, String label, List<String> keys, String alias) {
        String test = exists(schema.vertices().get(label), keys, alias);
        String identity = schema.identityLabel(label);
        if (!identity.equals(label)) test += " AND " + exists(schema.vertices().get(identity), keys, alias + "p");
        return test;
    }

    private static String exists(Schema.Mapping mapping, List<String> keys, String alias) {
        return "EXISTS (SELECT 1 FROM " + ident(mapping.table()) + " " + alias + " WHERE "
                + KeySql.equal(KeySql.columns(alias, mapping.ids()), keys) + ")";
    }
}
