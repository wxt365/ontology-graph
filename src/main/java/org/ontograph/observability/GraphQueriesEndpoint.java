package org.ontograph.observability;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

/**
 * 仅由独立回环运维端口暴露的只读摘要，不接受终止查询或读取原文的操作。
 */
@Component
@Endpoint(id = "graphqueries")
public final class GraphQueriesEndpoint {
    private final QueryMetrics metrics;

    public GraphQueriesEndpoint(QueryMetrics metrics) {
        this.metrics = metrics;
    }

    @ReadOperation
    public QueryMetrics.ActiveQueries active() {
        return metrics.activeQueries();
    }
}
