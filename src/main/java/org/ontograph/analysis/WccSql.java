package org.ontograph.analysis;

import java.util.*;

import org.ontograph.executor.sql.KeySql;
import org.ontograph.executor.sql.ResultShape;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/** 全图投影只按原生身份域枚举；不做逐顶点SQL，也不把异构键转为字符串连接。 */
public final class WccSql {
    private WccSql() {}

    public static SortedMap<String, List<String>> domains(Schema schema, WccProjection projection) {
        var result = new TreeMap<String, List<String>>();
        for (String label : projection.vertexLabels())
            result.computeIfAbsent(schema.identityLabel(label), ignored -> new ArrayList<>()).add(label);
        return Collections.unmodifiableSortedMap(result);
    }

    public static Compiler.Plan vertices(Schema schema, String identity, List<String> labels, int remaining) {
        int width = schema.vertices().get(identity).ids().size();
        return new Compiler.Plan("SELECT DISTINCT " + names(width) + " FROM (" + selected(schema, labels)
                + ") v LIMIT " + (remaining + 1), List.of(), new ResultShape(List.of(new ResultShape.Key(width))));
    }

    public static Compiler.Plan edges(Schema schema, Schema.Mapping edge, SortedMap<String, List<String>> domains,
                                      int remaining) {
        String fromIdentity = schema.identityLabel(edge.from()), toIdentity = schema.identityLabel(edge.to());
        var ids = KeySql.columns("e", edge.ids());
        var from = KeySql.columns("e", edge.sources());
        var to = KeySql.columns("e", edge.targets());
        var columns = new ArrayList<>(ids);
        columns.addAll(from); columns.addAll(to);
        String sql = "WITH sv AS (" + selected(schema, domains.get(fromIdentity)) + "), tv AS ("
                + selected(schema, domains.get(toIdentity)) + ") SELECT DISTINCT " + String.join(",", columns)
                + " FROM " + ident(edge.table()) + " e WHERE " + KeySql.present(ids)
                + " AND " + member(schema, edge.from(), from, "s")
                + " AND " + member(schema, edge.to(), to, "t")
                + " AND EXISTS (SELECT 1 FROM sv WHERE " + KeySql.equal(from, qualifiedNames("sv", from.size())) + ")"
                + " AND EXISTS (SELECT 1 FROM tv WHERE " + KeySql.equal(to, qualifiedNames("tv", to.size())) + ")"
                + " LIMIT " + (remaining + 1);
        return new Compiler.Plan(sql, List.of(), new ResultShape(List.of(new ResultShape.Key(ids.size()),
                new ResultShape.Key(from.size()), new ResultShape.Key(to.size()))));
    }

    private static String selected(Schema schema, List<String> labels) {
        var branches = new ArrayList<String>();
        for (String label : labels) {
            var mapping = schema.vertices().get(label);
            var ids = KeySql.columns("v", mapping.ids());
            var columns = new ArrayList<String>();
            for (int i = 0; i < ids.size(); i++) columns.add(ids.get(i) + " AS k" + i);
            branches.add("SELECT DISTINCT " + String.join(",", columns) + " FROM " + ident(mapping.table())
                    + " v WHERE " + KeySql.present(ids) + " AND " + member(schema, label, ids, "m"));
        }
        return String.join(" UNION ", branches);
    }

    private static String names(int width) {
        var names = new ArrayList<String>();
        for (int i = 0; i < width; i++) names.add("k" + i);
        return String.join(",", names);
    }

    private static List<String> qualifiedNames(String alias, int width) {
        var names = new ArrayList<String>();
        for (int i = 0; i < width; i++) names.add(alias + ".k" + i);
        return names;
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
