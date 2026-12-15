package org.ontograph.service;

import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Map;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.QueryMetrics;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 查询失败诊断必须保留原异常和资源记账，同时避免泄露SQL、凭据或异常消息。 */
class DorisQueryExecutionDiagnosticsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final DataSource pool = mock(DataSource.class);
    private final Semaphore slots = new Semaphore(1);
    private final DorisQueryExecution execution = new DorisQueryExecution(pool, slots,
            new QueryMetrics(registry, 0), TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT,
            QueryResultLimits.DEFAULT, null);
    private final Logger logger = (Logger) LoggerFactory.getLogger(DorisQueryExecution.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final GraphService.PublishedSchema published;

    DorisQueryExecutionDiagnosticsTest() throws Exception {
        published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")), "test");
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void close() {
        logger.detachAppender(appender);
        appender.stop();
        registry.close();
    }

    @Test
    void query_sqlFailure_logsSafeCodesAndKeepsOriginalException() throws Exception {
        var error = new SQLException("私密SQL、参数和密码", "HY000", 1234);
        when(pool.getConnection()).thenThrow(error);

        assertSame(error, assertThrows(SQLException.class, () -> execution.query(published,
                "MATCH (n:person) RETURN n.name AS name", Map.of(), new QueryCancellation(), null)));

        assertSafeLog("sqlState=HY000 vendorCode=1234", "私密");
        assertIdle();
    }

    @Test
    void explore_timeoutWithMissingOrInvalidState_neverLogsMessageAsState() throws Exception {
        for (String state : new String[] {null, "", "jdbc:mysql://private\nsecret"}) {
            appender.list.clear();
            var error = new SQLTimeoutException("私密连接地址", state, 77);
            doThrow(error).when(pool).getConnection();

            assertSame(error, assertThrows(SQLTimeoutException.class, () -> execution.explore(published,
                    published.schema(), "neighbor", new QueryCancellation(), (columns, runner) -> {
                        throw new AssertionError("借连接失败后不得执行探索");
                    })));

            assertSafeLog("sqlState=unknown vendorCode=77", "private", "secret", "私密");
            assertIdle();
        }
    }

    @Test
    void query_expectedCancellation_doesNotProduceSqlFailureWarning() {
        var cancellation = new QueryCancellation();
        cancellation.cancel();

        assertThrows(QueryCancellation.Cancelled.class, () -> execution.query(published,
                "MATCH (n:person) RETURN n.name AS name", Map.of(), cancellation, null));

        assertTrue(appender.list.isEmpty());
        verifyNoInteractions(pool);
        assertIdle();
    }

    private void assertSafeLog(String codes, String... forbidden) {
        assertEquals(1, appender.list.size());
        var event = appender.list.getFirst();
        String message = event.getFormattedMessage();
        assertTrue(message.matches(".*requestId=[0-9a-f-]{36} .*"));
        assertTrue(message.contains(codes));
        for (String value : forbidden) assertFalse(message.contains(value));
        assertNull(event.getThrowableProxy(), "不能附带可能包含SQL或凭据的异常栈");
    }

    private void assertIdle() {
        assertEquals(1, slots.availablePermits());
        assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
    }
}
