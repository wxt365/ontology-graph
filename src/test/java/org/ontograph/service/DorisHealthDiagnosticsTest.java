package org.ontograph.service;

import java.nio.file.Path;
import java.sql.*;
import javax.sql.DataSource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.observability.QueryMetrics;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 失败诊断不得回显JDBC私有正文、增加重试、修改期限或覆盖原始异常。 */
class DorisHealthDiagnosticsTest {
    @TempDir Path state;

    private GraphService service(DataSource source) throws Exception {
        return GraphServiceFixture.create(new ObjectMapper(), state, source, 8,
                new QueryMetrics(new SimpleMeterRegistry(), 0));
    }

    static final class Logs implements AutoCloseable {
        final Logger logger = (Logger) LoggerFactory.getLogger(GraphService.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        Logs() {
            appender.start();
            logger.addAppender(appender);
        }

        String single() {
            assertEquals(1, appender.list.size());
            assertNull(appender.list.getFirst().getThrowableProxy(), "不能把敏感JDBC异常作为堆栈写出");
            String value = appender.list.getFirst().getFormattedMessage();
            assertFalse(value.contains("private-secret"));
            return value;
        }

        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void acquire_failure_keepsPoolSnapshotAndOriginalException_withoutRetry() throws Exception {
        var source = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        when(source.getHikariPoolMXBean()).thenReturn(pool);
        when(pool.getActiveConnections()).thenReturn(8);
        when(pool.getIdleConnections()).thenReturn(0);
        when(pool.getThreadsAwaitingConnection()).thenReturn(2);
        var failure = new SQLTransientConnectionException("private-secret", "08001");
        when(source.getConnection()).thenThrow(failure);
        var service = service(source);
        try (var logs = new Logs()) {
            assertSame(failure, assertThrows(SQLException.class, service::verifyDoris));
            String value = logs.single();
            assertTrue(value.contains("stage=ACQUIRE type=SQLTransientConnectionException sqlState=08001"));
            assertTrue(value.contains("poolActive=8 poolIdle=0 poolPending=2"));
        }
        verify(source).getConnection();
    }

    @Test
    void identity_failure_preservesFiveSecondBudgetAndClosesResources() throws Exception {
        var source = mock(DataSource.class);
        var db = mock(Connection.class);
        var statement = mock(Statement.class);
        when(source.getConnection()).thenReturn(db);
        when(db.createStatement()).thenReturn(statement);
        var failure = new SQLTimeoutException("private-secret", "HYT00");
        when(statement.executeQuery(anyString())).thenThrow(failure);
        var service = service(source);
        try (var logs = new Logs()) {
            assertSame(failure, assertThrows(SQLException.class, service::verifyDoris));
            assertTrue(logs.single().contains("stage=IDENTITY type=SQLTimeoutException"));
        }
        verify(statement).setQueryTimeout(5);
        verify(statement).executeQuery("SELECT @@version_comment, DATABASE()");
        verify(statement).close();
        verify(db).close();
    }

    private DataSource healthy(Connection db) throws Exception {
        var source = mock(DataSource.class);
        var statement = mock(Statement.class);
        var rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(db);
        when(db.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("Apache Doris");
        when(rows.getString(2)).thenReturn("private-secret");
        return source;
    }

    @Test
    void release_failure_hasDistinctStage_andNeverLogsDatabaseName() throws Exception {
        var db = mock(Connection.class);
        var service = service(healthy(db));
        var failure = new SQLException("private-secret", "08006");
        doThrow(failure).when(db).close();
        try (var logs = new Logs()) {
            assertSame(failure, assertThrows(SQLException.class, service::verifyDoris));
            assertTrue(logs.single().contains("stage=RELEASE"));
        }
    }

    @Test
    void invalidSqlState_andUnavailablePoolMetrics_cannotLeakOrReplaceFailure() throws Exception {
        var source = mock(HikariDataSource.class);
        var failure = new SQLException("private-secret", "private-secret");
        when(source.getConnection()).thenThrow(failure);
        when(source.getHikariPoolMXBean()).thenThrow(new IllegalStateException("private-secret"));
        var service = service(source);
        try (var logs = new Logs()) {
            assertSame(failure, assertThrows(SQLException.class, service::verifyDoris));
            String value = logs.single();
            assertTrue(value.contains("sqlState=UNKNOWN"));
            assertTrue(value.contains("poolActive=-1 poolIdle=-1 poolPending=-1"));
        }
    }

    @Test
    void healthy_probe_doesNotEmitFailureOrChangeSelectedDatabase() throws Exception {
        var db = mock(Connection.class);
        var service = service(healthy(db));
        try (var logs = new Logs()) {
            service.verifyDoris();
            assertTrue(logs.appender.list.isEmpty());
        }
        verify(db).close();
        verify(db, never()).setCatalog(anyString());
    }
}
