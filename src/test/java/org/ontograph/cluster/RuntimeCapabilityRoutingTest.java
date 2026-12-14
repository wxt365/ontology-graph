package org.ontograph.cluster;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.api.RuntimeCapabilitiesController;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeCapabilityRoutingTest {
    @Test
    void capabilities_bypassesWorkRoutingWhileDraining_andDoesNotAccessMembership() throws Exception {
        var properties = new ClusterProperties(true, "node-a", Map.of(
                "node-a", URI.create("http://127.0.0.1:18001"),
                "node-b", URI.create("http://127.0.0.1:18002")), 1000, 15000, 3600000, 60000, 60000, 8);
        var admission = new WorkAdmission(properties);
        admission.drain();
        // 此路径不依赖成员表或执行账本；若过滤器意外访问它们，测试会直接失败。
        var filter = new ClusterRoutingFilter(properties, null, null, new InstanceIdentity(),
                admission, new ObjectMapper());
        try {
            var reached = new AtomicBoolean();
            filter.doFilter(new MockHttpServletRequest("GET", RuntimeCapabilitiesController.PATH),
                    new MockHttpServletResponse(), (request, response) -> reached.set(true));
            assertTrue(reached.get());
        } finally {
            filter.close();
        }
    }
}
