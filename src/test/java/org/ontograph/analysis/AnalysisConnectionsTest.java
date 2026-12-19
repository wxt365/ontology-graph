package org.ontograph.analysis;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisConnectionsTest {
    @Test
    void pool_clonesConnectionSettingsButOwnsIndependentMaximumAndLifecycle() {
        var business = new HikariDataSource();
        var registry = new SimpleMeterRegistry();
        business.setJdbcUrl("jdbc:mysql://127.0.0.1:1/not-connected");
        business.setUsername("test-user"); business.setPassword("test-only-value");
        business.setMaximumPoolSize(8); business.setMinimumIdle(1);
        business.addDataSourceProperty("socketTimeout", 60000);
        try {
            var connections = new AnalysisConnections(business, AnalysisProperties.DEFAULT, registry);
            try {
                var pool = (HikariDataSource) connections.source();
                assertEquals(1, pool.getMaximumPoolSize()); assertEquals(0, pool.getMinimumIdle());
                assertEquals("ontograph-doris-analysis", pool.getPoolName());
                assertEquals(business.getJdbcUrl(), pool.getJdbcUrl()); assertEquals(business.getUsername(), pool.getUsername());
                assertEquals(60000, pool.getDataSourceProperties().get("socketTimeout"));
                assertEquals(8, business.getMaximumPoolSize()); assertEquals(1, business.getMinimumIdle());
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            } finally {connections.close();}
            assertFalse(business.isClosed(), "关闭独立池不能关闭业务池");
        } finally {business.close(); registry.close();}
    }
}
