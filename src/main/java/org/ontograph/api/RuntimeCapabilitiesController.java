package org.ontograph.api;

import java.util.List;

import org.ontograph.api.vo.response.RuntimeCapabilitiesResponse;
import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.metadata.storage.MetadataReaderFloor;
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
    @GetMapping(value = PATH, params = "!format")
    public ResponseEntity<RuntimeCapabilitiesResponse> capabilities() {
        var result = new RuntimeCapabilitiesResponse(1, identity.id(), cluster.enabled(),
                cluster.enabled() ? cluster.node() : null,
                cluster.enabled() ? cluster.peers().keySet().stream().sorted().toList() : List.of(), admission.state(),
                MetadataReaderFloor.supportedCapabilities());
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(result);
    }

    /** v1 预检严格检查字段集合，仅显式请求新版时增加映射能力。 */
    @GetMapping(value = PATH, params = "format")
    public ResponseEntity<?> negotiated(@org.springframework.web.bind.annotation.RequestParam String format) {
        if ("1".equals(format)) return capabilities();
        if (!"2".equals(format)) throw new GraphController.Failure(400, "INVALID_FORMAT", "能力格式须为1或2");
        var current = java.util.Objects.requireNonNull(capabilities().getBody());
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("format", 2);
        result.put("instanceId", current.instanceId());
        result.put("clustered", current.clustered());
        result.put("node", current.node());
        result.put("configuredNodes", current.configuredNodes());
        result.put("state", current.state());
        result.put("readerCapabilities", current.readerCapabilities());
        result.put("mappingCapabilities", List.of("qualifiedTable", "crossDatabase", "crossCatalog"));
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(result);
    }
}
