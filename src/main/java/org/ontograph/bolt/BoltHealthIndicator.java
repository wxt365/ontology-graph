package org.ontograph.bolt;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 检查已启用的连接器是否完成启动；禁用 Bolt 时不影响纯 REST 部署的就绪状态。
 */
@Component("bolt")
final class BoltHealthIndicator implements HealthIndicator {
    private final BoltServer server;
    private final BoltProperties properties;

    BoltHealthIndicator(BoltServer server, BoltProperties properties) {
        this.server = server;
        this.properties = properties;
    }

    @Override
    public Health health() {
        return (!properties.isEnabled() || server.isRunning() ? Health.up() : Health.down()).build();
    }
}
