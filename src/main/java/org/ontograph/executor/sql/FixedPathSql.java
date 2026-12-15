package org.ontograph.executor.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.planner.Compiler;

/** 身份键已定位端点的深固定链直接交给 Doris，继续沿用遍历的总执行期限。 */
public record FixedPathSql(Compiler.Plan plan, int timeoutMs) implements Compiler.TraversalExecution {
    public FixedPathSql {
        Objects.requireNonNull(plan, "固定路径SQL计划不能为空");
        if (timeoutMs < 1) throw new IllegalArgumentException("固定路径执行期限必须为正数");
    }

    @Override
    public List<List<Object>> execute(Connection db, QueryCancellation cancellation, Query.ExecutionLimits limits)
            throws SQLException {
        cancellation.check();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int seconds = (int) Math.min(limits.timeoutSeconds(), (timeoutMs + 999L) / 1000);
        var rows = Query.execute(db, plan, seconds, cancellation, limits);
        cancellation.check();
        if (deadline - System.nanoTime() <= 0)
            throw new Query.ExecutionTimeout("固定路径查询超时", timeoutMs);
        return rows;
    }
}
