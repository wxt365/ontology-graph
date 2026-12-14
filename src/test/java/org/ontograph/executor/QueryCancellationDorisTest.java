package org.ontograph.executor;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.ontograph.executor.sql.Query;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Doris 取消验证，只运行带唯一标记的 SLEEP 查询，不创建或修改业务数据。
 */
@EnabledIfEnvironmentVariable(named = "DORIS_TEST_URL", matches = ".+")
class QueryCancellationDorisTest {
    @Test
    void cancel_runningDorisQuery_terminatesExecutionAndAllowsPoolReuse() throws Exception {
        String base = System.getenv("DORIS_TEST_URL");
        String marker = "ontograph_cancel_" + UUID.randomUUID().toString().replace("-", "");
        var cancellation = new QueryCancellation();
        try (var pool = new HikariDataSource();
             var monitor = DriverManager.getConnection(base, System.getenv("GRAPH_USER"), System.getenv("GRAPH_PASSWORD"));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            pool.setJdbcUrl(base);
            pool.setUsername(System.getenv("GRAPH_USER"));
            pool.setPassword(System.getenv("GRAPH_PASSWORD"));
            pool.setMaximumPoolSize(1);
            pool.addDataSourceProperty("connectTimeout", "3000");
            pool.addDataSourceProperty("socketTimeout", "10000");
            try {
                var pending = executor.submit(() -> {
                    try (var db = pool.getConnection()) {
                        // 使用实际扫描计划验证取消。Doris 4.1.5 的纯常量 SLEEP 在 KILL 返回后仍可能继续等待，
                        // 不能把该特殊表达式当作表扫描取消的替身，也不能通过放宽 3 秒期限掩盖它。
                        return Query.execute(db, new Compiler.Plan("SELECT SLEEP(15) FROM numbers(\"number\"=\"1\") /* "
                                + marker + " */", List.of()), 20, cancellation);
                    }
                });
                assertTrue(waitForQuery(monitor, marker, true, 5000), "未在 Doris 中观察到测试查询开始执行");
                cancellation.cancel();
                assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                        () -> pending.get(3, TimeUnit.SECONDS)).getCause());
                assertTrue(waitForQuery(monitor, marker, false, 3000), "取消后 Doris 仍在执行该查询");
                try (var db = pool.getConnection(); var statement = db.createStatement(); var rows = statement.executeQuery("SELECT 1")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1));
                }
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            } finally {
                cancellation.cancel();
            }
        }
    }

    private static boolean waitForQuery(Connection monitor, String marker, boolean expected, int timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        do {
            boolean found = false;
            try (var statement = monitor.createStatement()) {
                statement.setQueryTimeout(2);
                try (var rows = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (rows.next()) {
                        String sql = rows.getString("Info");
                        if (sql != null && sql.contains(marker)) found = true;
                    }
                }
            }
            if (found == expected) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }
}
