package org.ontograph.bolt;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.impl.query.QueryExecutionKernelException;
import org.neo4j.kernel.impl.query.QuerySubscriber;
import org.neo4j.values.virtual.VirtualValues;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 直接运行官方数据库SPI的异常出口，验证状态与失败后结果额度归还。 */
class BoltFailureClassificationTest {
    @Test
    void executeQuery_classifiesFailuresAndReleasesReservation() throws Exception {
        var errors = List.of(new SQLTimeoutException(), new SQLException("private", "HY000", 3024),
                new SQLException("private", "57014", 0), new SQLException("private", "08006", 0),
                new Query.Busy(), new Query.ResultLimit("budget"), new Query.TraversalLimit(1),
                new IllegalArgumentException("invalid"), new QueryCancellation.Cancelled());
        var statuses = List.of(Status.Transaction.TransactionTimedOut, Status.Transaction.TransactionTimedOut,
                Status.Transaction.TransactionTimedOut, Status.General.UnknownError,
                Status.General.DatabaseUnavailable, Status.Statement.ExecutionFailed, Status.Statement.ExecutionFailed,
                Status.Statement.ArgumentError, Status.Transaction.Terminated);
        var service = mock(GraphService.class);
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("example")).thenReturn(Optional.of(published));
        var database = new DorisBoltDatabase(service, 1).database("example", null);
        var login = mock(LoginContext.class, RETURNS_DEEP_STUBS);
        when(login.subject().getAuthenticationResult()).thenReturn(AuthenticationResult.SUCCESS);
        for (int i = 0; i < errors.size(); i++) {
            var error = errors.get(i);
            doAnswer(call -> { throw error; }).when(service).query(eq(published), anyString(), anyMap(), any(), anyString());
            var tx = database.beginTransaction(KernelTransaction.Type.IMPLICIT, login, null, List.of(), null,
                    org.neo4j.boltmessages.AccessMode.READ, Map.of(), null, null);
            var wrapped = assertThrows(QueryExecutionKernelException.class,
                    () -> tx.executeQuery("MATCH (n) RETURN n", VirtualValues.EMPTY_MAP, false, mock(QuerySubscriber.class)));
            assertEquals(statuses.get(i), wrapped.status());
            tx.close();
        }
        // 已取消事务不会执行服务，即便后续源端错误标记为超时，取消仍然优先。
        var tx = database.beginTransaction(KernelTransaction.Type.IMPLICIT, login, null, List.of(), null,
                org.neo4j.boltmessages.AccessMode.READ, Map.of(), null, null);
        tx.markForTermination();
        clearInvocations(service);
        var cancelled = assertThrows(QueryExecutionKernelException.class,
                () -> tx.executeQuery("query", VirtualValues.EMPTY_MAP, false, mock(QuerySubscriber.class)));
        assertEquals(Status.Transaction.Terminated, cancelled.status());
        verifyNoInteractions(service);
    }
}
