package org.ontograph.cluster;

import java.net.URI;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import org.springframework.test.util.ReflectionTestUtils;

import org.ontograph.api.HttpRequestLimits;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.metadata.storage.ClusterRepository;

import static org.junit.jupiter.api.Assertions.*;

class ClusterRequestBodyLimitTest {
    @Test void forward_usesConfiguredBodyBudget_beforeOpeningRemoteConnection() throws Exception {
        var properties = new ClusterProperties(true, "node-a", Map.of(
                "node-a", URI.create("http://127.0.0.1:18001"),
                "node-b", URI.create("http://127.0.0.1:1")), 1000, 15000, 3600000, 60000, 60000, 8);
        String remote = "00000000-0000-4000-8000-000000000001";
        var target = new ClusterRepository.Node("node-b", remote, "READY", true);
        var filter = new ClusterRoutingFilter(properties, null, null, new InstanceIdentity(),
                new WorkAdmission(properties), new ObjectMapper(), new HttpRequestLimits(DataSize.ofBytes(128)));
        try {
            var request = new MockHttpServletRequest("POST", "/workbench/api/graphs/modern/exploration/neighbors");
            request.setUserPrincipal(() -> "owner");
            request.addHeader(HttpExecutions.INSTANCE_HEADER, remote);
            request.setContent(new byte[129]);
            var response = new MockHttpServletResponse();
            // 直接验证已确定目标后的转发分支，不依赖成员库、网络端口或JVM动态代理附件能力。
            var error = assertThrows(ClusterFailure.class, () -> ReflectionTestUtils.invokeMethod(filter,
                    "forward", request, response, target, remote, null, false));
            assertEquals(413, error.status());
            assertEquals("BODY_TOO_LARGE", error.code());
            assertTrue(error.getMessage().contains("限制=128字节"));
        } finally {
            filter.close();
        }
    }
}
