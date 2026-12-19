package org.ontograph.cluster;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisRoutingTest {
    @Test
    void jobs_forwardOnlyToTrustedOwnerPreservePagingAndDoNotReadMembershipWhileDraining() throws Exception {
        var remote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger(); var query = new AtomicReference<String>();
        remote.createContext("/", exchange -> {
            requests.incrementAndGet(); query.set(exchange.getRequestURI().getRawQuery());
            assertEquals("Basic test", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("1", exchange.getRequestHeaders().getFirst("X-Ontograph-Cluster-Hop"));
            byte[] value = "{\"rows\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, value.length); exchange.getResponseBody().write(value); exchange.close();
        });
        remote.start();
        var properties = new ClusterProperties(true, "node-a", Map.of("node-a", URI.create("http://127.0.0.1:18001"),
                "node-b", URI.create("http://127.0.0.1:" + remote.getAddress().getPort())), 1000, 15000, 3600000, 60000, 1000, 1);
        var admission = new WorkAdmission(properties); admission.drain();
        var filter = new ClusterRoutingFilter(properties, null, null, new InstanceIdentity(), admission, new ObjectMapper());
        String id = UUID.randomUUID().toString();
        try {
            var request = new MockHttpServletRequest("GET", "/workbench/api/graphs/g/analysis/node-b/" + id + "/results");
            request.setUserPrincipal(() -> "user"); request.addHeader("Authorization", "Basic test");
            request.setQueryString("limit=17&after=opaque");
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (ignored, unused) -> fail("远端作业不能在当前节点重新执行"));
            assertEquals(200, response.getStatus()); assertEquals("limit=17&after=opaque", query.get());
            assertEquals(1, requests.get());

            var local = new MockHttpServletRequest("POST", "/workbench/api/graphs/g/analysis/node-a/" + id + "/cancel");
            local.setUserPrincipal(() -> "user");
            var reached = new AtomicBoolean();
            filter.doFilter(local, new MockHttpServletResponse(), (a, b) -> reached.set(true));
            assertTrue(reached.get(), "本地取消在排空时仍需可达");
            var unknown = new MockHttpServletRequest("GET", "/workbench/api/graphs/g/analysis/evil/" + id);
            unknown.setUserPrincipal(() -> "user");
            var denied = new MockHttpServletResponse(); filter.doFilter(unknown, denied, (a,b) -> fail());
            assertEquals(400, denied.getStatus()); assertEquals(1, requests.get());
            var loop = new MockHttpServletRequest("GET", "/workbench/api/graphs/g/analysis/node-b/" + id);
            loop.setUserPrincipal(() -> "user"); loop.addHeader("X-Ontograph-Cluster-Hop", "1");
            var stopped = new MockHttpServletResponse(); filter.doFilter(loop, stopped, (a,b) -> fail());
            assertEquals(503, stopped.getStatus()); assertEquals(1, requests.get());
        } finally {filter.close(); remote.stop(0);}
    }
}
