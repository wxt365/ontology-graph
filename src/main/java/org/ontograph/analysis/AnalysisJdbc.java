package org.ontograph.analysis;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.ontograph.executor.sql.Query;
import org.ontograph.planner.Compiler;

/** 独立作业池上的流式扫描，每次仅装配一行，不把完整投影复制到JDBC行列表。 */
public final class AnalysisJdbc {
    private AnalysisJdbc() {}

    @FunctionalInterface
    public interface RowConsumer { void accept(List<Object> row) throws SQLException; }

    public static void scan(Connection db, Compiler.Plan plan, AnalysisRun run, RowConsumer consumer) throws SQLException {
        run.check();
        var stmt = db.prepareStatement(plan.sql());
        try (var closed = run.cancellation().closing(stmt)) {
            stmt.setQueryTimeout(run.sqlSeconds());
            stmt.setFetchSize(Integer.MIN_VALUE);
            if (!plan.parameters().isEmpty()) throw new IllegalArgumentException("WCC投影不接受自由SQL参数");
            try (var registration = run.cancellation().register(stmt)) {
                run.statement();
                var rows = stmt.executeQuery();
                try (var closedRows = run.cancellation().closing(rows)) {
                    int width = rows.getMetaData().getColumnCount();
                    var rowLimits = new Query.ExecutionLimits(run.limits().sqlTimeoutSeconds(),
                            run.limits().maxRowBytes().toBytes(), run.limits().maxRowBytes().toBytes());
                    while (rows.next()) {
                        run.jdbcRow();
                        var row = new ArrayList<Object>();
                        for (int i = 1; i <= width; i++) row.add(rows.getObject(i));
                        // 流式扫描只驻留一行；累计工作集由投影索引计量，不能把历史传输量当成驻留内存。
                        new Query.ResultBudget(rowLimits).addRow(row);
                        consumer.accept(plan.shape().read(row));
                    }
                    run.check();
                }
            }
        } catch (SQLException error) {
            if (run.cancellation().isCancelled()) throw new org.ontograph.executor.QueryCancellation.Cancelled();
            throw error;
        }
    }
}
