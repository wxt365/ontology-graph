package org.ontograph.metadata.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Component;

/**
 * 元数据库使用独立连接池；不注册DataSource Bean，避免替换Doris的业务连接池。
 */
@Component
@EnableConfigurationProperties(MetadataStorage.Properties.class)
public final class MetadataStorage implements AutoCloseable {
    public enum Mode {FILE, POSTGRESQL, MYSQL}

    @ConfigurationProperties("graph.metadata")
    public record Properties(@DefaultValue("FILE") Mode mode,
                             @DefaultValue("") String jdbcUrl, @DefaultValue("") String username,
                             @DefaultValue("") String password,
                             @DefaultValue("4") int maximumPoolSize, @DefaultValue("1") int minimumIdle,
                             @DefaultValue("3000") long connectionTimeoutMs,
                             @DefaultValue("1000") long validationTimeoutMs,
                             @DefaultValue("5") int statementTimeoutSeconds) {
    }

    private final HikariDataSource pool;
    private final MetadataDatabase database;

    public MetadataStorage(Properties properties) {
        if (properties.mode() == Mode.FILE) {
            pool = null;
            database = null;
            return;
        }
        if (properties.maximumPoolSize() < 1 || properties.maximumPoolSize() > 64
                || properties.minimumIdle() < 0 || properties.minimumIdle() > properties.maximumPoolSize()
                || properties.connectionTimeoutMs() < 250 || properties.connectionTimeoutMs() > 60000
                || properties.validationTimeoutMs() < 250 || properties.validationTimeoutMs() >= properties.connectionTimeoutMs()
                || properties.statementTimeoutSeconds() < 1 || properties.statementTimeoutSeconds() > 60)
            throw new IllegalArgumentException("元数据库连接池或期限配置不合法");
        String prefix = properties.mode() == Mode.POSTGRESQL ? "jdbc:postgresql:" : "jdbc:mysql:";
        if (properties.jdbcUrl() == null || !properties.jdbcUrl().startsWith(prefix) || properties.username().isBlank())
            throw new IllegalArgumentException("必须配置与类型一致的元数据库URL及独立账号");
        var config = new HikariConfig();
        config.setJdbcUrl(properties.jdbcUrl());
        config.setUsername(properties.username());
        config.setPassword(properties.password());
        config.setDriverClassName(properties.mode() == Mode.POSTGRESQL ? "org.postgresql.Driver" : "com.mysql.cj.jdbc.Driver");
        config.setPoolName("ontograph-metadata");
        config.setMaximumPoolSize(properties.maximumPoolSize());
        config.setMinimumIdle(properties.minimumIdle());
        config.setConnectionTimeout(properties.connectionTimeoutMs());
        config.setValidationTimeout(properties.validationTimeoutMs());
        int networkMs = (properties.statementTimeoutSeconds() + 2) * 1000;
        if (properties.mode() == Mode.POSTGRESQL) {
            config.addDataSourceProperty("connectTimeout", (properties.connectionTimeoutMs() + 999) / 1000);
            config.addDataSourceProperty("socketTimeout", properties.statementTimeoutSeconds() + 2);
            config.addDataSourceProperty("tcpKeepAlive", true);
        } else {
            config.addDataSourceProperty("connectTimeout", properties.connectionTimeoutMs());
            config.addDataSourceProperty("socketTimeout", networkMs);
        }
        pool = new HikariDataSource(config);
        database = new MetadataDatabase(pool, MetadataDatabase.Dialect.valueOf(properties.mode().name()), properties.statementTimeoutSeconds());
        try {
            database.verify();
        } catch (RuntimeException | Error error) {
            pool.close();
            throw error;
        }
    }

    public MetadataDatabase database() {
        return database;
    }

    @Override
    @PreDestroy
    public void close() {
        if (pool != null) pool.close();
    }
}
