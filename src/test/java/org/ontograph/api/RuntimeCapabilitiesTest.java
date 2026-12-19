package org.ontograph.api;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.security.HttpSecurityConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 只装配MVC和原业务认证，能力读取不需要Doris、元数据库或Bolt。
 */
class RuntimeCapabilitiesTest {
    static class Api {
        @Bean
        ClusterProperties cluster() {
            return new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);
        }

        @Bean
        InstanceIdentity identity() {
            return new InstanceIdentity();
        }

        @Bean
        WorkAdmission admission(ClusterProperties cluster) {
            return new WorkAdmission(cluster);
        }

        @Bean
        RuntimeCapabilitiesController capabilities(InstanceIdentity identity, WorkAdmission admission,
                                                   ClusterProperties cluster) {
            return new RuntimeCapabilitiesController(identity, admission, cluster);
        }
    }

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, WebMvcAutoConfiguration.class))
            .withUserConfiguration(HttpSecurityConfiguration.class, Api.class)
            .withPropertyValues("server.address=127.0.0.1", "server.port=8080",
                    "management.server.address=127.0.0.1", "management.server.port=8081",
                    "graph.http.username=probe", "graph.http.password=test-only-password");

    private MockMvc mvc(org.springframework.web.context.WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private String authorization() {
        return "Basic " + Base64.getEncoder().encodeToString(
                "probe:test-only-password".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void capabilities_requiresExistingBusinessAuthentication_andReportsSameBootIdentity() {
        runner.run(context -> {
            var mvc = mvc(context);
            mvc.perform(get(RuntimeCapabilitiesController.PATH)).andExpect(status().isUnauthorized());
            var result = mvc.perform(get(RuntimeCapabilitiesController.PATH).header("Authorization", authorization()))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.format").value(1)).andExpect(jsonPath("$.clustered").value(false))
                    .andExpect(jsonPath("$.instanceId").value(context.getBean(InstanceIdentity.class).id()))
                    .andExpect(jsonPath("$.readerCapabilities[0]").value("query-history-expiration-v1"))
                    .andExpect(jsonPath("$.readerCapabilities[1]").value("reachability-assets-v1"))
                    .andExpect(jsonPath("$.readerCapabilities[2]").value("local-graph-analysis-assets-v1"))
                    .andExpect(jsonPath("$.readerCapabilities[3]").value("weighted-path-assets-v1"))
                    .andExpect(jsonPath("$.state").value("READY")).andReturn();
            assertFalse(result.getResponse().getContentAsString().contains("test-only-password"));
            assertNull(result.getRequest().getSession(false));
        });
    }

    @Test
    void capabilities_remainsReadableDuringDrainAndStop_withoutClaimingReadiness() {
        runner.run(context -> {
            var admission = context.getBean(WorkAdmission.class);
            admission.drain();
            var mvc = mvc(context);
            mvc.perform(get(RuntimeCapabilitiesController.PATH).header("Authorization", authorization()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAINING"));
            admission.stop();
            mvc.perform(get(RuntimeCapabilitiesController.PATH).header("Authorization", authorization()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("STOPPING"));
        });
    }

    @Test
    void capabilities_newApplicationContextHasDifferentIdentity() {
        String[] first = new String[1];
        runner.run(context -> first[0] = context.getBean(InstanceIdentity.class).id());
        runner.run(context -> assertNotEquals(first[0], context.getBean(InstanceIdentity.class).id()));
    }
}
