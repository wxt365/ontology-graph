package org.ontograph.analysis;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** 后台作业独立连接预算；最大连接数与实际作业线程相同，不侵占业务池。 */
@Component
@EnableConfigurationProperties(AnalysisProperties.class)
public final class AnalysisConnections {
    private final HikariDataSource pool;
    public AnalysisConnections(DataSource business, AnalysisProperties limits, MeterRegistry registry) {
        if (!(business instanceof HikariDataSource source)) throw new IllegalArgumentException("图分析要求Hikari业务连接配置");
        var config = new HikariConfig();
        source.copyStateTo(config);
        config.setPoolName("ontograph-doris-analysis");
        config.setMaximumPoolSize(limits.workers()); config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        config.setMetricsTrackerFactory(null); config.setMetricRegistry(null);
        config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry));
        pool = new HikariDataSource(config);
    }
    public DataSource source() { return pool; }
    @PreDestroy public void close() { pool.close(); }
}
