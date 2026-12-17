package org.ontograph;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/**
 * 本次随机测试库的所有权。创建和清理各借独立连接，不复用可能已经断开的业务/监控连接。
 * 必须作为最外层try-with-resources使用，使清理失败以suppressed保留，而不覆盖测试原异常。
 */
final class DorisTestDatabase implements AutoCloseable {
    @FunctionalInterface
    interface Connections {
        Connection open() throws SQLException;
    }

    private final String name;
    private final Connections connections;
    private boolean closed;

    private DorisTestDatabase(String name, Connections connections) {
        this.name = name;
        this.connections = connections;
    }

    static DorisTestDatabase create(String base, String prefix) throws SQLException {
        String user = System.getenv("GRAPH_USER"), password = System.getenv("GRAPH_PASSWORD");
        return create(prefix, () -> DriverManager.getConnection(base, user, password));
    }

    static DorisTestDatabase create(String prefix, Connections connections) throws SQLException {
        if (prefix == null || !prefix.matches("[a-z][a-z0-9_]{0,30}"))
            throw new IllegalArgumentException("测试库前缀必须为小写安全标识");
        var owned = new DorisTestDatabase(prefix + "_" + UUID.randomUUID().toString().replace("-", ""), connections);
        boolean created = false;
        try (var db = connections.open(); var statement = db.createStatement()) {
            statement.execute("CREATE DATABASE " + owned.name);
            created = true;
        } catch (SQLException | RuntimeException | Error failure) {
            // CREATE已返回成功、但创建连接关闭失败时，仍清理本次确实拥有的库。
            if (created) {
                try { owned.close(); }
                catch (SQLException | RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        return owned;
    }

    String name() {
        return name;
    }

    @Override
    public void close() throws SQLException {
        if (closed) return;
        closed = true;
        // 不做重试，也不吞掉清理失败；DROP失败须令验收失败。
        try (var db = connections.open(); var statement = db.createStatement()) {
            statement.execute("DROP DATABASE " + name);
        }
    }
}
