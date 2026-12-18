package org.ontograph.service;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.observability.QueryMetrics;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 用真实Hikari池及受控JDBC连接复现资源争用，避免只验证构造参数。 */
class DorisHealthConnectionsTest {
    @TempDir Path state;
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    @AfterEach
    void closeMetrics() {
        metrics.close();
    }

    private HikariDataSource business(AtomicBoolean fail) throws Exception {
        var delegate = mock(DataSource.class);
        when(delegate.getLoginTimeout()).thenReturn(1);
        when(delegate.getConnection()).thenAnswer(invocation -> {
            var db = mock(Connection.class);
            when(db.isValid(anyInt())).thenReturn(true);
            when(db.getAutoCommit()).thenReturn(true);
            when(db.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
            var statement = mock(Statement.class);
            var rows = mock(ResultSet.class);
            when(db.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenAnswer(query -> {
                if (fail.get()) throw new SQLException("测试上游失联", "08006");
                return rows;
            });
            when(rows.next()).thenReturn(true);
            when(rows.getString(1)).thenReturn("Apache Doris");
            when(rows.getString(2)).thenReturn("test_graph");
            return db;
        });
        var source = new HikariDataSource();
        source.setPoolName("test-business");
        source.setDataSource(delegate);
        source.setMaximumPoolSize(2);
        source.setMinimumIdle(0);
        source.setConnectionTimeout(250);
        source.setValidationTimeout(250);
        source.addDataSourceProperty("socketTimeout", "60000");
        return source;
    }

    private GraphService service(DataSource business, SimpleMeterRegistry metrics,
            DorisHealthConnections health) throws Exception {
        return new GraphService(new ObjectMapper(), state, business, 8,
                new QueryMetrics(metrics, 0), TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT,
                QueryResultLimits.DEFAULT, null, null, QueryAdmissionLimits.IMMEDIATE,
                ReachabilityLimits.DEFAULT, health);
    }

    @Test
    void verify_fullBusinessPool_usesIndependentConnectionAndClosesOnlyHealthPool() throws Exception {
        try (var business = business(new AtomicBoolean());
                var first = business.getConnection(); var second = business.getConnection()) {
            var health = new DorisHealthConnections(business, metrics);
            try {
                var source = (HikariDataSource) health.source();
                service(business, metrics, health).verifyDoris();
                assertEquals(2, business.getHikariPoolMXBean().getActiveConnections());
                assertEquals(0, source.getHikariPoolMXBean().getActiveConnections());
                assertEquals(1, source.getMaximumPoolSize());
                assertEquals(business.getConnectionTimeout(), source.getConnectionTimeout());
                assertEquals(business.getDataSourceProperties(), source.getDataSourceProperties());
                assertEquals(1, metrics.get("hikaricp.connections.max")
                        .tag("pool", DorisHealthConnections.POOL_NAME).gauge().value());
                assertEquals(2, business.getMaximumPoolSize(), "不能修改业务池容量");
            } finally {
                health.close();
            }
            assertTrue(((HikariDataSource) health.source()).isClosed());
            assertFalse(business.isClosed());
            assertEquals(2, business.getHikariPoolMXBean().getActiveConnections());
        }
    }

    @Test
    void verify_upstreamFailure_isNotHiddenByPoolIsolation() throws Exception {
        var fail = new AtomicBoolean();
        try (var business = business(fail)) {
            var health = new DorisHealthConnections(business, metrics);
            try {
                var service = service(business, metrics, health);
                service.verifyDoris();
                fail.set(true);
                assertEquals("08006", assertThrows(SQLException.class, service::verifyDoris).getSQLState());
                assertEquals(0, ((HikariDataSource) health.source()).getHikariPoolMXBean().getActiveConnections());
            } finally {
                health.close();
            }
        }
    }

    @Test
    void constructor_nonHikariSource_rejectsUnknownPoolConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> new DorisHealthConnections(mock(DataSource.class), metrics));
    }
}
