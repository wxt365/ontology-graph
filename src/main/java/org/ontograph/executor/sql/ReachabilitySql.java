package org.ontograph.executor.sql;

import java.sql.SQLException;
import java.util.*;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

import static org.ontograph.metadata.Schema.ident;

/** 多源BFS只读取不同的原生键对，不能按目标MIN(source)丢掉来源候选。 */
public final class ReachabilitySql {
    /** 两个带符号 long 加分隔符最多 42 字节，256 对的载荷小于 11 KiB。 */
    public static final int PAIRS_PER_ROW = 256;

    private ReachabilitySql() {
    }

    public static Compiler.Plan neighbors(Schema schema, VariablePath.Expansion expansion,
                                          List<Object> batch, int remaining) throws SQLException {
        return pairs(schema, expansion, batch, remaining, false);
    }

    /** 同身份域的双向关系只读一次物理键对，反向展开时再去除自环。 */
    public static Compiler.Plan incident(Schema schema, VariablePath.Expansion expansion,
                                         List<Object> batch, int remaining) throws SQLException {
        return pairs(schema, expansion, batch, remaining, true);
    }

    /** 深层单向搜索可尝试一次取得有界小图，超过探测上限时整批丢弃。 */
    public static Compiler.Plan projection(Schema schema, VariablePath.Expansion expansion, int maximum)
            throws SQLException {
        return pairs(schema, expansion, null, maximum, false);
    }

    /** 在成员校验、去重和探测上限之后分组。分组次序不参与 BFS 距离和来源的裁决。 */
    public static Compiler.Plan integerBatches(Compiler.Plan pairs) {
        String sql = "SELECT COUNT(*), GROUP_CONCAT(CONCAT(CAST(source_id AS STRING), ',', "
                + "CAST(target_id AS STRING), ';'), '') FROM ("
                + "SELECT source_id, target_id, ROW_NUMBER() OVER () AS pos FROM (" + pairs.sql()
                + ") pairs) numbered GROUP BY ((pos - 1) DIV " + PAIRS_PER_ROW + ")";
        return new Compiler.Plan(sql, pairs.parameters());
    }

    private static Compiler.Plan pairs(Schema schema, VariablePath.Expansion expansion,
                                       List<Object> batch, int remaining, boolean both) throws SQLException {
        var edge = schema.edges().get(expansion.relation().label());
        var from = KeySql.columns("e", expansion.reverse() ? edge.targets() : edge.sources());
        var to = KeySql.columns("e", expansion.reverse() ? edge.sources() : edge.targets());
        var projections = new ArrayList<>(KeySql.projections(from, "source_id"));
        projections.addAll(KeySql.projections(to, "target_id"));
        var parameters = new ArrayList<Object>();
        String sql = "SELECT DISTINCT " + String.join(",", projections) + " FROM " + ident(edge.table()) + " e WHERE "
                + (both ? "(" + KeySql.in(from, batch, parameters) + " OR " + KeySql.in(to, batch, parameters) + ") AND "
                        : batch == null ? "" : KeySql.in(from, batch, parameters) + " AND ")
                + KeySql.present(KeySql.columns("e", edge.ids()))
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
