package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/** 多源BFS只读取不同的原生键对，不能按目标MIN(source)丢掉来源候选。 */
public final class ReachabilitySql {
    private ReachabilitySql() {
    }

    public static Compiler.Plan neighbors(Schema schema, VariablePath.Expansion expansion,
                                          List<Object> batch, int remaining) throws SQLException {
        var edge = schema.edges().get(expansion.relation().label());
        var from = KeySql.columns("e", expansion.reverse() ? edge.targets() : edge.sources());
        var to = KeySql.columns("e", expansion.reverse() ? edge.sources() : edge.targets());
        var projections = new ArrayList<>(KeySql.projections(from, "source_id"));
        projections.addAll(KeySql.projections(to, "target_id"));
        var parameters = new ArrayList<Object>();
        String sql = "SELECT DISTINCT " + String.join(",", projections) + " FROM " + ident(edge.table()) + " e WHERE "
                + KeySql.in(from, batch, parameters) + " AND " + KeySql.present(KeySql.columns("e", edge.ids()))
                + " AND " + member(schema, expansion.from(), from, "s")
                + " AND " + member(schema, expansion.to(), to, "t")
                + (expansion.omitLoops() ? " AND " + KeySql.different(from, to) : "")
                + " LIMIT " + (remaining + 1);
        return new Compiler.Plan(sql, List.copyOf(parameters), new ResultShape(List.of(
                new ResultShape.Key(from.size()), new ResultShape.Key(to.size()))));
    }

    /** 主身份与所选端点标签同时存在，排除悬空边及失去主身份的子标签行。 */
    private static String member(Schema schema, String label, List<String> keys, String alias) {
        var mapping = schema.vertices().get(label);
        String result = exists(mapping, keys, alias);
        String identity = schema.identityLabel(label);
        if (!identity.equals(label)) result += " AND " + exists(schema.vertices().get(identity), keys, alias + "p");
        return "(" + result + ")";
    }

    private static String exists(Schema.Mapping mapping, List<String> keys, String alias) {
        return "EXISTS (SELECT 1 FROM " + ident(mapping.table()) + " " + alias + " WHERE "
                + KeySql.equal(KeySql.columns(alias, mapping.ids()), keys) + ")";
    }
}
