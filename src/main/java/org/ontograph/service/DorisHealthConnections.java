package org.ontograph.service;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

/**
 * 健康探针独占一个连接，避免业务池占满时把本机排队误判为Doris失联。
 * 不注册为DataSource Bean，保持Spring Boot的业务池自动装配及类型查找唯一。
 */
@Component
public final class DorisHealthConnections {
    /** 每个实例额外至多一个探针连接，不占用或扩大业务查询额度。 */
    public static final int MAX_CONNECTIONS = 1;
    public static final String POOL_NAME = "ontograph-doris-health";

    private final HikariDataSource source;

    public DorisHealthConnections(DataSource business, MeterRegistry metrics) {
        if (!(business instanceof HikariDataSource hikari))
            throw new IllegalArgumentException("Doris健康池要求业务连接使用HikariCP");
        var config = new HikariConfig();
        // 复用相同端点、身份、驱动属性及网络/借用期限；不因健康检查放宽任何超时。
        hikari.copyStateTo(config);
        config.setPoolName(POOL_NAME);
        config.setMaximumPoolSize(MAX_CONNECTIONS);
        config.setMinimumIdle(MAX_CONNECTIONS);
        // Hikari禁止同时配置两种监控入口；先解除继承的工厂，再为新池绑定独立标签。
        if (config.getMetricsTrackerFactory() != null)
            config.setMetricsTrackerFactory(null);
        config.setMetricRegistry(null);
        config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(metrics));
        source = new HikariDataSource(config);
    }

    DataSource source() {
        return source;
    }

    @PreDestroy
    public void close() {
        // 仅关闭自身资源，业务池仍由Spring Boot管理。
        source.close();
    }
}
