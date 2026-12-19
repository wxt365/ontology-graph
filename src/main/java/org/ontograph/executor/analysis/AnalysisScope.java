package org.ontograph.executor.analysis;

import java.sql.SQLException;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.observability.QuerySummary;

/** 数据库和CPU循环共用的总期限；独立于每条SQL的秒级超时。 */
public record AnalysisScope(QueryCancellation cancellation, long deadline, LocalAnalysisLimits limits) {
    public void check() throws SQLException {
        cancellation.check();
        if (deadline - System.nanoTime() <= 0)
            throw new Query.ExecutionTimeout("局部图分析总期限已耗尽", limits.timeoutMs());
    }

    public void count(String name, long maximum, long observed) {
        if (observed > maximum) throw new Query.TraversalLimit("局部图分析超过" + name + "预算，请缩小输入范围",
                new QuerySummary.Limit(name, maximum, observed));
    }
}
