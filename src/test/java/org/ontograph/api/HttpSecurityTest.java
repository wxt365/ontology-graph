package org.ontograph.api;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.ontograph.api.vo.response.QualityCheckResponse;
import org.ontograph.metadata.Schema;
import org.ontograph.security.HttpSecurityConfiguration;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HttpSecurityTest {
    private static final String USER = "AppUser", PASSWORD = "test:密钥";
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, ValidationAutoConfiguration.class, WebMvcAutoConfiguration.class))
            .withUserConfiguration(HttpSecurityConfiguration.class, TestApi.class)
            .withPropertyValues("server.address=127.0.0.1", "server.port=8080", "management.server.address=127.0.0.1", "management.server.port=8081");

    // 显式注册的 lite 测试配置，避免真实服务的包扫描装配这些 Mock。
    static class TestApi {
        @Bean
        GraphService graphService() {
            return mock(GraphService.class);
        }

        @Bean
        GraphController controller(GraphService service, ObjectMapper json, Validator validator) {
            return new GraphController(service, json, validator);
        }

        @Bean
        GraphErrors errors() {
            return new GraphErrors();
        }
    }

    private static MockMvc mvc(org.springframework.web.context.WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private WebApplicationContextRunner authenticated() {
        return runner.withPropertyValues("graph.http.username=" + USER, "graph.http.password=" + PASSWORD);
    }

    private static GraphService.PublishedSchema published() throws Exception {
        return new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
    }

    @Test
    void request_anonymousBusinessCallsAreRejectedBeforeAnyServiceWork() {
        authenticated().run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var mvc = mvc(context);
            for (var request : List.of(get("/graphs/modern/schema"), put("/graphs/modern/schema").contentType("application/json").content("{"),
                    get("/graphs/modern/schema/versions"), get("/graphs/modern/schema/versions/1"),
                    post("/graphs/modern/schema/rollback").contentType("application/json").content("{"),
                    post("/graphs/modern/query").contentType("application/json").content("{"),
                    post("/graphs/modern/quality/check").contentType("application/json").content("{}"))) {
                var result = mvc.perform(request).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"OntoGraph\", charset=\"UTF-8\""))
                        .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE)).andReturn();
                assertNull(result.getRequest().getSession(false));
                assertFalse(result.getResponse().getContentAsString().contains(PASSWORD));
            }
            verifyNoInteractions(context.getBean(GraphService.class));
        });
    }

    @Test
    void request_repeatedValidCredentialsRemainValidAndDoNotCreateLoginSession() {
        authenticated().run(context -> {
            var service = context.getBean(GraphService.class);
            var published = published();
            when(service.schema("modern")).thenReturn(Optional.of(published));
            when(service.publish(eq("modern"), any(), eq(0L))).thenReturn(published);
            when(service.query(eq(published), any(), any(), any(), anyString())).thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(1)), false));
            when(service.checkQuality(eq(published), any())).thenReturn(new QualityCheckResponse(1, true, true, 1, 1, 1, List.of()));
            var mvc = mvc(context);
            String credentials = basic(USER, PASSWORD);
            for (int i = 0; i < 3; i++)
                mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, credentials)).andExpect(status().isOk())
                        .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            mvc.perform(put("/graphs/modern/schema?expectedVersion=0").header(HttpHeaders.AUTHORIZATION, credentials).contentType("application/json")
                    .content(new ObjectMapper().writeValueAsString(published.schema()))).andExpect(status().isOk());
            mvc.perform(post("/graphs/modern/query").header(HttpHeaders.AUTHORIZATION, credentials).contentType("application/json")
                    .content("{\"cypher\":\"MATCH (n:person) RETURN count(*)\"}")).andExpect(status().isOk());
            mvc.perform(post("/graphs/modern/quality/check").header(HttpHeaders.AUTHORIZATION, credentials).contentType("application/json").content("{}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(true));
            mvc.perform(get("/graphs/modern/schema")).andExpect(status().isUnauthorized());
            mvc.perform(post("/graphs/modern/query").header(HttpHeaders.AUTHORIZATION, credentials).contentType("application/json").content("{"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        });
    }

    @Test
    void request_wrongOrMalformedCredentialsHaveSameFailureAndDoNotReachService() {
        authenticated().run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var mvc = mvc(context);
            for (String credentials : List.of(basic(USER, "wrong"), basic("appuser", PASSWORD), "Basic ***", "Basic ", "Bearer token", basic(USER, "x".repeat(73)), "Basic " + "x".repeat(4096)))
                mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, credentials))
                        .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                        .andExpect(jsonPath("$.message").value("HTTP 认证失败"));
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic(USER, PASSWORD), basic(USER, PASSWORD)))
                    .andExpect(status().isUnauthorized());
            verifyNoInteractions(context.getBean(GraphService.class));
        });
    }

    @Test
    void request_extraPasswordSuffixCannotAuthenticateByBcryptPrefix() {
        String password = "x".repeat(72);
        runner.withPropertyValues("graph.http.username=" + USER, "graph.http.password=" + password).run(context -> {
            var service = context.getBean(GraphService.class);
            when(service.schema("modern")).thenReturn(Optional.of(published()));
            var mvc = mvc(context);
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic(USER, password))).andExpect(status().isOk());
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic(USER, password + "extra"))).andExpect(status().isUnauthorized());
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic(USER, password))).andExpect(status().isOk());
            verify(service, times(2)).schema("modern");
        });
    }

    @Test
    void request_defaultAnonymousLoopbackModeKeepsExistingJsonContract() {
        runner.run(context -> {
            var service = context.getBean(GraphService.class);
            when(service.schema("modern")).thenReturn(Optional.of(published()));
            var mvc = mvc(context);
            mvc.perform(get("/graphs/modern/schema")).andExpect(status().isOk());
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, "Basic invalid")).andExpect(status().isOk());
            mvc.perform(post("/graphs/modern/query").contentType("application/json").content("{"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        });
    }

    @Test
    void startup_invalidNetworkOrCredentialConfigurationFailsClosed() {
        for (String property : List.of("server.address=0.0.0.0", "graph.http.username=only-user", "graph.http.password=only-password",
                "management.server.address=0.0.0.0", "management.server.port=8080"))
            runner.withPropertyValues(property).run(context -> assertNotNull(context.getStartupFailure()));
    }
}
