package org.ontograph.observability;

import java.io.IOException;

import org.ontograph.cluster.ClusterLifecycle;
import org.springframework.boot.actuate.endpoint.annotation.*;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.ontograph.cluster.ClusterFailure;

import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 仅通过原有独立回环运维端口控制排空，不在业务端口暴露停机操作。
 */
@Component
@Endpoint(id = "graphcluster")
public final class ClusterEndpoint {
    private final ClusterLifecycle lifecycle;

    public ClusterEndpoint(ClusterLifecycle lifecycle) {
        this.lifecycle = lifecycle;
    }

    @ReadOperation
    public ClusterLifecycle.Status status() {
        return lifecycle.status();
    }

    @WriteOperation
    public WebEndpointResponse<?> command(String action) {
        try {
            return new WebEndpointResponse<>(lifecycle.command(action));
        } catch (ClusterFailure error) {
            return new WebEndpointResponse<>(Map.of("code", error.code(), "message", error.getMessage()), error.status());
        } catch (IllegalArgumentException error) {
            return new WebEndpointResponse<>(Map.of("code", "INVALID_CLUSTER_ACTION", "message", "action只能为DRAIN或RESUME"), 400);
        } catch (IOException error) {
            return new WebEndpointResponse<>(Map.of("code", "STORE_UNAVAILABLE", "message", "排空状态提交未知，请读取原实例状态核实"), 503);
        }
    }
}
