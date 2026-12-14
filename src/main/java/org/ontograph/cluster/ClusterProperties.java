package org.ontograph.cluster;

import java.net.URI;
import java.util.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * peers由部署方提供；客户端标识及数据库记录都不能引入新的代理地址。
 */
@ConfigurationProperties("graph.cluster")
public record ClusterProperties(@DefaultValue("false") boolean enabled, @DefaultValue("") String node,
                                Map<String, URI> peers, @DefaultValue("1000") long heartbeatMs,
                                @DefaultValue("15000") long leaseMs,
                                @DefaultValue("3600000") long recoveryMs, @DefaultValue("60000") long drainMs,
                                @DefaultValue("60000") long proxyTimeoutMs, @DefaultValue("8") int maxForwarded) {
    public ClusterProperties {
        peers = peers == null ? Map.of() : Map.copyOf(peers);
        if (enabled) {
            if (node == null || !node.matches("[a-z][a-z0-9-]{0,63}") || !peers.containsKey(node) || peers.size() < 2 || peers.size() > 256)
                throw new IllegalArgumentException("集群须配置当前节点及2到256个可信节点地址");
            peers.forEach((name, uri) -> {
                if (!name.matches("[a-z][a-z0-9-]{0,63}") || uri == null || !Set.of("http", "https").contains(uri.getScheme())
                        || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getUserInfo() != null
                        || uri.getQuery() != null || uri.getFragment() != null || !(uri.getPath().isEmpty() || uri.getPath().equals("/")))
                    throw new IllegalArgumentException("可信节点须为含显式端口的HTTP(S)根地址，不能含凭据或查询串");
            });
            if (heartbeatMs < 100 || heartbeatMs > 10000 || leaseMs < heartbeatMs * 3 || leaseMs > 120000
                    || recoveryMs < 60000 || recoveryMs > 86400000 || drainMs < 1000 || drainMs > 3600000
                    || proxyTimeoutMs < 1000 || proxyTimeoutMs > 3600000 || maxForwarded < 1 || maxForwarded > 64)
                throw new IllegalArgumentException("集群心跳、恢复、排空或代理预算超出范围");
        }
    }
}
