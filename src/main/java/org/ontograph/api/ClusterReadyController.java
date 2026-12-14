package org.ontograph.api;

import org.ontograph.cluster.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * 统一入口使用与业务相同的认证检查接流状态；运维地址及成员表不随响应泄露。
 */
@RestController
public final class ClusterReadyController {
    private final WorkAdmission admission;
    private final InstanceIdentity identity;
    private final ClusterProperties properties;

    public ClusterReadyController(WorkAdmission admission, InstanceIdentity identity, ClusterProperties properties) {
        this.admission = admission;
        this.identity = identity;
        this.properties = properties;
    }

    public record Ready(String instanceId, WorkAdmission.State state) {
    }

    @GetMapping("/cluster/ready")
    public ResponseEntity<Ready> ready() {
        return ResponseEntity.status(properties.enabled() && admission.accepting() ? 200 : 503).body(new Ready(identity.id(), admission.state()));
    }

    /**
     * 活跃通道与新工作准入分别探测，所有实例排空时仍能定向查询状态和请求停止。
     */
    @GetMapping("/cluster/live")
    public ResponseEntity<Ready> live() {
        var state = admission.state();
        boolean alive = properties.enabled() && state != WorkAdmission.State.STARTING && state != WorkAdmission.State.STOPPING;
        return ResponseEntity.status(alive ? 200 : 503).body(new Ready(identity.id(), state));
    }
}
