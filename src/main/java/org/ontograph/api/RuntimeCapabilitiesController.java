package org.ontograph.api;

import java.util.List;

import org.ontograph.api.vo.response.RuntimeCapabilitiesResponse;
import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.workbench.QueryHistoryMaintenance;
import org.ontograph.workbench.ReachabilityAssets;
import org.ontograph.workbench.LocalAnalysisAssets;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 直连实例能力探测；沿用业务认证，不访问Doris或元数据库，不代表整个部署已经升级。
 */
@RestController
public final class RuntimeCapabilitiesController {
    public static final String PATH = "/runtime/capabilities";
    private final InstanceIdentity identity;
    private final WorkAdmission admission;
    private final ClusterProperties cluster;

    public RuntimeCapabilitiesController(InstanceIdentity identity, WorkAdmission admission,
                                         ClusterProperties cluster) {
        this.identity = identity;
        this.admission = admission;
        this.cluster = cluster;
    }

    /**
     * 排空期间仍可探测代码能力；state只表示本地准入状态，不替代依赖健康检查。
     */
    @GetMapping(PATH)
    public ResponseEntity<RuntimeCapabilitiesResponse> capabilities() {
        var result = new RuntimeCapabilitiesResponse(1, identity.id(), cluster.enabled(),
                cluster.enabled() ? cluster.node() : null,
                cluster.enabled() ? cluster.peers().keySet().stream().sorted().toList() : List.of(), admission.state(),
                List.of(QueryHistoryMaintenance.CAPABILITY, ReachabilityAssets.CAPABILITY, LocalAnalysisAssets.CAPABILITY));
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(result);
    }
}
