package org.ontograph;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Properties;

import com.mysql.cj.conf.ConnectionUrl;
import com.mysql.cj.conf.HostInfo;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** 只断开本地代理入口，验证真实驱动/连接池的异常与后续恢复，不停止Doris节点。 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class DorisJdbcFailoverTest {
    @ParameterizedTest(name = "prepared={0}")
    @ValueSource(booleans = {false, true})
    void query_primaryEntryDisconnects_preservesSqlFailureAndRecoversThroughFallback(boolean prepared) throws Exception {
        String source = System.getenv("DORIS_TEST_URL");
        var parsed = ConnectionUrl.getConnectionUrlInstance(source, new Properties());
        var hosts = parsed.getHostsList();
        String query = source.contains("?") ? source.substring(source.indexOf('?')) : "";
        String primary = "jdbc:mysql://" + address(hosts.getFirst()) + "/information_schema" + query;
        try (var proxy = new FaultProxy(primary)) {
            String entry = proxy.jdbcUrl(primary);
            int path = entry.indexOf('/', "jdbc:mysql://".length());
            var fallback = new ArrayList<String>();
            // 集群优先转到其他FE；单FE开发环境仍可用直连路径验证代理入口恢复。
            for (int i = 1; i < hosts.size(); i++) fallback.add(address(hosts.get(i)));
            fallback.add(address(hosts.getFirst()));
            String url = entry.substring(0, path) + "," + String.join(",", fallback)
                    + "/information_schema" + query;
            var config = new HikariConfig();
            config.setJdbcUrl(url);
            config.setUsername(System.getenv("GRAPH_USER"));
            config.setPassword(System.getenv("GRAPH_PASSWORD"));
            config.setMaximumPoolSize(8);
            config.setMinimumIdle(1);
            config.setConnectionTimeout(3000);
            config.setValidationTimeout(1000);
            config.addDataSourceProperty("connectTimeout", 3000);
            config.addDataSourceProperty("socketTimeout", 60000);
            config.addDataSourceProperty("enableQueryTimeouts", true);
            config.addDataSourceProperty("netTimeoutForStreamingResults", 0);
            try (var pool = new HikariDataSource(config)) {
                try (var connection = pool.getConnection()) {
                    assertEquals(1, value(connection, prepared));
                    proxy.mode(FaultProxy.Mode.DISCONNECT);
                    // 旧驱动会在stopQueryTimer中用NPE掩盖连接错误，必须保留SQLException语义。
                    assertThrows(SQLException.class, () -> value(connection, prepared));
                }
                for (int i = 0; i < 2; i++) {
                    try (var connection = pool.getConnection()) {
                        assertEquals(1, value(connection, prepared), "后续独立请求必须经备用入口恢复");
                    }
                }
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                assertEquals(0, pool.getHikariPoolMXBean().getThreadsAwaitingConnection());
            }
        }
    }

    private static int value(Connection connection, boolean prepared) throws SQLException {
        try (var statement = prepared ? connection.prepareStatement("SELECT 1") : connection.createStatement()) {
            statement.setQueryTimeout(5);
            assertEquals(5, statement.getQueryTimeout(), "故障恢复不能通过禁用语句期限实现");
            try (var rows = statement instanceof PreparedStatement query
                    ? query.executeQuery() : statement.executeQuery("SELECT 1")) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private static String address(HostInfo host) {
        String name = host.getHost();
        return (name.contains(":") ? "[" + name + "]" : name) + ":" + host.getPort();
    }
}
