package org.ontograph.observability;

import java.sql.SQLException;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import org.ontograph.service.GraphService;

/**
 * 就绪检查复用启动校验：确认可借连接、目标为 Doris 且会话已选库，不读取业务数据。
 */
public @Component("doris")
final class DorisHealthIndicator implements HealthIndicator {
    private final GraphService service;

    DorisHealthIndicator(GraphService service) {
        this.service = service;
    }

    @Override
    public Health health() {
        try {
            service.verifyDoris();
            return Health.up().build();
        } catch (SQLException | RuntimeException error) {
            // 健康响应不携带异常消息，避免 JDBC 地址及认证信息通过运维接口泄露。
            return Health.down().build();
        }
    }
}
