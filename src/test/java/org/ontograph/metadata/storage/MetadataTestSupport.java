package org.ontograph.metadata.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.util.UUID;

/**
 * 仅连接测试脚本显式提供的独立、可丢弃元数据库，不读取业务连接配置。
 */
public final class MetadataTestSupport implements AutoCloseable {
    public final HikariDataSource pool;
    public final MetadataDatabase database;

    public MetadataTestSupport() {
        if (!"true".equals(System.getenv("GRAPH_TEST_METADATA_DISPOSABLE")))
            throw new IllegalStateException("必须显式配置独立可丢弃元数据库");
        String url = System.getenv("GRAPH_TEST_METADATA_URL");
        if (url == null || !url.contains("/graph_meta_test_"))
            throw new IllegalStateException("测试库名称必须以graph_meta_test_开头");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("GRAPH_TEST_METADATA_USER"));
        config.setPassword(System.getenv("GRAPH_TEST_METADATA_PASSWORD"));
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(2000);
        pool = new HikariDataSource(config);
        database = new MetadataDatabase(pool, url.startsWith("jdbc:postgresql:") ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL, 3);
        database.verify();
    }

    public static String graph() {
        return "meta-" + UUID.randomUUID().toString().replace("-", "");
    }

    @Override
    public void close() {
        pool.close();
    }
}
