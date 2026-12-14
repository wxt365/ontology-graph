package org.ontograph.api;

import java.sql.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.observability.QueryMetrics;

import static org.junit.jupiter.api.Assertions.*;

/** 通过真实账本和HTTP异常出口验证共享分类，没有源端连接或生产数据。 */
class QueryFailureContractTest {
    @Test
    void failures_ledgerHttpAndMetrics_agree() throws Exception {
        var errors = List.of(new SQLTimeoutException(), new SQLException("private", "HY000", 3024),
                new SQLException("private", "57014", 0), new SQLException("private", "08006", 0));
        for (var error : errors) {
            boolean timeout = error != errors.getLast();
            String code = timeout ? "QUERY_TIMEOUT" : "DORIS_ERROR";
            var ledger = new HttpExecutions(8, 30000, 120000);
            String id = UUID.randomUUID().toString(), path = "/graphs/example/query";
            ledger.reserve("example", id, "user", path);
            assertSame(error, assertThrows(SQLException.class,
                    () -> ledger.run("example", id, "user", path, c -> { throw error; })));
            assertEquals(code, ledger.status("example", id, "user").errorCode());
            var response = new GraphErrors().doris(error);
            assertEquals(timeout ? 504 : 502, response.getStatusCode().value());
            assertEquals(code, response.getBody().code());
            assertEquals(timeout ? QueryMetrics.Outcome.TIMEOUT : QueryMetrics.Outcome.DORIS_ERROR,
                    QueryMetrics.outcome(error, false));
            assertEquals(QueryMetrics.Outcome.CANCELLED, QueryMetrics.outcome(error, true));
        }
    }

    @Test
    void cancellationAndBudgets_keepPriorityAndDomainCodes() throws Exception {
        var errors = List.of(new Query.Busy(), new Query.ResultLimit("budget"), new Query.TraversalLimit(1),
                new IllegalArgumentException("invalid"), new QueryCancellation.Cancelled());
        var codes = List.of("QUERY_BUSY", "RESULT_LIMIT", "TRAVERSAL_LIMIT", "INVALID_QUERY", "QUERY_CANCELLED");
        for (int i = 0; i < errors.size(); i++) {
            var error = errors.get(i);
            var ledger = new HttpExecutions(8, 30000, 120000);
            String id = UUID.randomUUID().toString(), path = "/graphs/example/query";
            ledger.reserve("example", id, "user", path);
            assertThrows(error.getClass(), () -> ledger.run("example", id, "user", path, c -> {
                if (error instanceof SQLException sql) throw sql;
                throw (RuntimeException) error;
            }));
            assertEquals(codes.get(i), ledger.status("example", id, "user").errorCode());
            assertEquals(error instanceof QueryCancellation.Cancelled ? HttpExecutions.State.CANCELLED : HttpExecutions.State.FAILED,
                    ledger.status("example", id, "user").state());
        }
        var ledger = new HttpExecutions(8, 30000, 120000);
        String id = UUID.randomUUID().toString(), path = "/graphs/example/query";
        ledger.reserve("example", id, "user", path);
        assertThrows(SQLException.class, () -> ledger.run("example", id, "user", path, c -> {
            c.cancel();
            throw new SQLException("private", "HY000", 3024);
        }));
        assertEquals("QUERY_CANCELLED", ledger.status("example", id, "user").errorCode());
    }
}
