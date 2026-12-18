package org.ontograph.executor.sql;

import java.util.ArrayList;
import java.util.List;

import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.metadata.Schema;
import org.ontograph.planner.Compiler;

/**
 * 纯距离搜索的一批邻接。只合并同一顶点映射的两个方向，确保UNION两侧原生键类型相同。
 * 路径对象需要保留边的方向，仍使用原来的独立读取；跨标签映射也不在此合并。
 */
public final class DistanceScan {
    private final VariablePath.Expansion first;
    private final VariablePath.Expansion second;

    private DistanceScan(VariablePath.Expansion first, VariablePath.Expansion second) {
        this.first = first;
        this.second = second;
    }

    public static List<DistanceScan> group(List<VariablePath.Expansion> expansions) {
        var result = new ArrayList<DistanceScan>();
        for (int index = 0; index < expansions.size(); index++) {
            var first = expansions.get(index);
            VariablePath.Expansion second = null;
            if (index + 1 < expansions.size()) {
                var next = expansions.get(index + 1);
                if (!first.reverse() && next.reverse() && first.from().equals(first.to())
                        && first.from().equals(next.from()) && first.to().equals(next.to())
                        && first.relation().equals(next.relation())) {
                    second = next;
                    index++;
                }
            }
            result.add(new DistanceScan(first, second));
        }
        return List.copyOf(result);
    }

    public String target() {
        return first.to();
    }

    public Compiler.Plan neighbors(Schema schema, List<Object> batch, int maximum) {
        var left = TraversalSql.distanceNeighbors(schema, first, batch, maximum);
        if (second == null) return left;
        var right = TraversalSql.distanceNeighbors(schema, second, batch, maximum);
        var parameters = new ArrayList<>(left.parameters());
        parameters.addAll(right.parameters());
        // 保留每个方向的原生聚合与自环规则。UNION ALL不跨方向去重，重复邻接仍进入原层预算。
        // 外层只读“剩余额度+1”，与依次读取两个方向相同，不能把合并变成额外的行额度。
        String sql = "SELECT * FROM ((" + left.sql() + ") UNION ALL (" + right.sql()
                + ")) adjacency LIMIT " + (maximum + 1);
        return new Compiler.Plan(sql, List.copyOf(parameters), left.shape());
    }
}
