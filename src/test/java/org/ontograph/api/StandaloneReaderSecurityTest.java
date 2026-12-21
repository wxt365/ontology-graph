package org.ontograph.api;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.storage.FileReaderFloor;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.cluster.*;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.ReaderAdmissionFixture;
import org.ontograph.security.HttpSecurityConfiguration;
import org.ontograph.service.GraphService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用实际认证链和执行控制器；不连接Doris或元数据库。
 */
class StandaloneReaderSecurityTest {
    @TempDir
    Path root;
    private static final String OWNER = "reader-test", PATH = "/graphs/modern/query";
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, ValidationAutoConfiguration.class, WebMvcAutoConfiguration.class))
            .withUserConfiguration(HttpSecurityConfiguration.class, TestApi.class)
            .withPropertyValues("server.address=127.0.0.1", "server.port=8080", "management.server.address=127.0.0.1",
                    "management.server.port=8081", "graph.http.username=" + OWNER, "graph.http.password=test-only-password");

    static class TestApi {
        @Bean
        MetadataStorage metadataStorage(@org.springframework.beans.factory.annotation.Value("${test.reader-file:false}") boolean file) throws Exception {
            return file ? ReaderAdmissionFixture.file() : new ReaderAdmissionFixture().storage;
        }

        @Bean
        WorkAdmission workAdmission(MetadataStorage storage) {
            var gate = new WorkAdmission(new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8), storage);
            gate.renew(WorkAdmission.State.READY, 15000);
            return gate;
        }

        @Bean
        StandaloneReaderLifecycle standaloneReaderLifecycle(MetadataStorage storage, WorkAdmission gate,
                                                            @org.springframework.beans.factory.annotation.Value("${graph.state-dir:.ontograph/schemas}") Path root,
                                                            @org.springframework.beans.factory.annotation.Value("${test.reader-interval-ms:1000}") long intervalMs) {
            return new StandaloneReaderLifecycle(new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8),
                    storage, new ReaderAdmissionProperties(intervalMs, 15000), gate, root);
        }

        @Bean
        InstanceIdentity identity() {
            return new InstanceIdentity();
        }

        @Bean
        HttpExecutions httpExecutions(WorkAdmission gate, InstanceIdentity identity) {
            return new HttpExecutions(32, 30000, 120000, identity, gate);
        }

        @Bean
        RuntimeCapabilitiesController runtimeCapabilitiesController(InstanceIdentity identity, WorkAdmission gate) {
            return new RuntimeCapabilitiesController(identity, gate,
                    new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8));
        }

        @Bean
        StandaloneReaderFilter standaloneReaderFilter(StandaloneReaderLifecycle lifecycle, WorkAdmission gate,
                                                      HttpExecutions executions, ObjectMapper json) {
            return new StandaloneReaderFilter(lifecycle, gate, executions, json);
        }

        @Bean
        GraphService graphService() {
            return mock(GraphService.class);
        }

        @Bean
        GraphController graphController(GraphService graphs, ObjectMapper json, Validator validator, HttpExecutions executions) {
            return new GraphController(graphs, json, validator, executions);
        }

        @Bean
        ExecutionController executionController(HttpExecutions executions, ObjectMapper json, Validator validator) {
            return new ExecutionController(executions, json, validator);
        }

        @Bean
        GraphErrors errors() {
            return new GraphErrors();
        }
    }

    private static MockMvc mvc(org.springframework.web.context.WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static String basic() {
        return "Basic " + Base64.getEncoder().encodeToString((OWNER + ":test-only-password").getBytes(StandardCharsets.UTF_8));
    }

    private static String endpoint(String id) {
        return "/workbench/api/graphs/modern/executions/" + id;
    }

    @Test
    void request_failureIsAfterAuthentication_andAllNewBusinessStops() {
        runner.run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var gate = context.getBean(WorkAdmission.class);
            gate.unavailable();
            var mvc = mvc(context);
            mvc.perform(get("/graphs/modern/schema")).andExpect(status().isUnauthorized());
            for (var request : java.util.List.of(get("/graphs/modern/schema"),
                    put("/graphs/modern/schema").contentType("application/json").content("{}"),
                    get("/workbench/api/graphs"), get("/workbench/api/catalog/tables"),
                    post(PATH).contentType("application/json").content("{}"),
                    put(endpoint(UUID.randomUUID().toString())).contentType("application/json").content("{}")))
                mvc.perform(request.header(HttpHeaders.AUTHORIZATION, basic()))
                        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("METADATA_READER_NOT_READY"));
            verifyNoInteractions(context.getBean(GraphService.class));
            gate.renew(WorkAdmission.State.READY, 15000);
            mvc.perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic())).andExpect(status().isNotFound());
            var registration = context.getBean("readerFilterRegistration", FilterRegistrationBean.class);
            assertFalse(registration.isEnabled(), "不能在认证前由Servlet容器再注册一次");
        });
    }

    @Test
    void request_acceptedReservationKeepsObservationCancellationAndBoundRun() {
        runner.run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var executions = context.getBean(HttpExecutions.class);
            String id = UUID.randomUUID().toString(), cancelId = UUID.randomUUID().toString();
            executions.reserve("modern", id, OWNER, PATH);
            executions.reserve("modern", cancelId, OWNER, PATH);
            context.getBean(WorkAdmission.class).unavailable();
            var mvc = mvc(context);
            mvc.perform(get(endpoint(id)).header(HttpHeaders.AUTHORIZATION, basic())).andExpect(status().isOk());
            mvc.perform(get(endpoint(id) + "/summary").header(HttpHeaders.AUTHORIZATION, basic())).andExpect(status().isOk());
            mvc.perform(put(endpoint(id)).header(HttpHeaders.AUTHORIZATION, basic()).contentType("application/json")
                    .content("{\"path\":\"" + PATH + "\"}")).andExpect(status().isOk());
            // 非法正文返回原控制器400，证明仅绑定RUN可穿过准入层，尚未执行业务。
            mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, basic()).header(HttpExecutions.HEADER, id)
                            .contentType("application/json").content("{"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
            mvc.perform(post(endpoint(cancelId) + "/cancel").header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
            mvc.perform(get(endpoint(UUID.randomUUID().toString())).header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isNotFound());
            mvc.perform(get(endpoint(id)).header(HttpHeaders.AUTHORIZATION, basic()).header(HttpExecutions.INSTANCE_HEADER, UUID.randomUUID()))
                    .andExpect(status().isConflict());
            verifyNoInteractions(context.getBean(GraphService.class));
            var service = context.getBean(GraphService.class);
            var published = new GraphService.PublishedSchema(1, new org.ontograph.metadata.Schema(Map.of(), Map.of()));
            when(service.schema("modern")).thenReturn(java.util.Optional.of(published));
            when(service.query(eq(published), anyString(), anyMap(), any(), anyString())).thenReturn(
                    new GraphService.Result(1, java.util.List.of("n"), java.util.List.of(java.util.List.of(1)), false));
            mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, basic()).header(HttpExecutions.HEADER, id)
                            .contentType("application/json").content("{\"cypher\":\"MATCH (n) RETURN n\",\"parameters\":{}}"))
                    .andExpect(status().isOk());
            assertEquals(HttpExecutions.State.SUCCEEDED, executions.status("modern", id, OWNER).state());
            mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, basic()).header(HttpExecutions.HEADER, id)
                            .contentType("application/json").content("{\"cypher\":\"MATCH (n) RETURN n\",\"parameters\":{}}"))
                    .andExpect(status().isConflict());
            verify(service, times(1)).query(eq(published), anyString(), anyMap(), any(), anyString());
        });
    }

    @Test
    void request_executionHeadersCannotBypassOwnerGraphPathOrConfirmation() {
        runner.run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var executions = context.getBean(HttpExecutions.class);
            String id = UUID.randomUUID().toString(), other = UUID.randomUUID().toString(), pending = UUID.randomUUID().toString();
            executions.reserve("modern", id, OWNER, PATH);
            executions.reserve("modern", other, "other-owner", PATH);
            executions.reserveRegistered("modern", pending, OWNER, PATH, true);
            context.getBean(WorkAdmission.class).unavailable();
            var mvc = mvc(context);
            for (var request : java.util.List.of(
                    post("/graphs/modern/schema/rollback").header(HttpExecutions.HEADER, id),
                    put("/graphs/modern/schema").header(HttpExecutions.HEADER, id),
                    post("/graphs/another/query").header(HttpExecutions.HEADER, id),
                    post(PATH).header(HttpExecutions.HEADER, other),
                    post(PATH).header(HttpExecutions.HEADER, pending),
                    post(PATH).header(HttpExecutions.HEADER, UUID.randomUUID()),
                    post(PATH).header(HttpExecutions.HEADER, id, id),
                    put(endpoint(other))))
                mvc.perform(request.header(HttpHeaders.AUTHORIZATION, basic()).contentType("application/json").content("{}"))
                        .andExpect(status().isServiceUnavailable());
            verifyNoInteractions(context.getBean(GraphService.class));
        });
    }

    @Test
    void request_fileModeUsesGate_andSpringConstructorDetectsSharedStorage() {
        runner.withPropertyValues("test.reader-file=true").run(context -> {
            assertTrue(context.getBean(StandaloneReaderLifecycle.class).enabled());
            context.getBean(WorkAdmission.class).unavailable();
            mvc(context).perform(get("/graphs/modern/schema").header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("METADATA_READER_NOT_READY"));
        });
        // 实际Spring构造选择不能误用单参数兼容构造，导致共享库以永久READY启动。
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(MetadataStorage.class, () -> {
                    try {
                        return new ReaderAdmissionFixture().storage;
                    } catch (Exception error) {
                        throw new IllegalStateException(error);
                    }
                }).withUserConfiguration(WorkAdmission.class, StandaloneReaderLifecycle.class).run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(WorkAdmission.State.STARTING, context.getBean(WorkAdmission.class).state());
                    assertTrue(context.getBean(StandaloneReaderLifecycle.class).enabled());
                    assertEquals(1000, context.getBean(ReaderAdmissionProperties.class).intervalMs());
                });
    }

    @Test
    void scheduledFileFailure_runtimeStateAndBusinessAdmissionAgree_whileOriginalControlRemainsAvailable() throws Exception {
        String token = UUID.randomUUID().toString();
        MetadataMaintenance.freezeFile(root, token);
        FileReaderFloor.enable(root, token, "query-history-expiration-v1");
        Path marker = root.resolve(".metadata-reader-floor");
        byte[] valid = Files.readAllBytes(marker);
        runner.withPropertyValues("test.reader-file=true", "graph.state-dir=" + root, "test.reader-interval-ms=100").run(context -> {
            clearInvocations(context.getBean(GraphService.class));
            var lifecycle = context.getBean(StandaloneReaderLifecycle.class);
            var gate = context.getBean(WorkAdmission.class);
            lifecycle.ready(new ApplicationReadyEvent(new SpringApplication(TestApi.class), new String[0],
                    context.getSourceApplicationContext(), Duration.ZERO));
            assertTrue(gate.accepting());
            var executions = context.getBean(HttpExecutions.class);
            String id = UUID.randomUUID().toString();
            executions.reserve("modern", id, OWNER, PATH);
            Files.writeString(marker, "{\"format\":1,\"requiredCapabilities\":[\"future-private-reader\"]}");
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (gate.accepting() && System.nanoTime() < deadline) Thread.sleep(20);
            assertEquals(WorkAdmission.State.UNAVAILABLE, gate.state());
            var mvc = mvc(context);
            mvc.perform(get(RuntimeCapabilitiesController.PATH)).andExpect(status().isUnauthorized());
            mvc.perform(get(RuntimeCapabilitiesController.PATH).header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("UNAVAILABLE"));
            for (var request : java.util.List.of(get("/workbench/api/catalog/tables"),
                    get("/graphs/modern/schema"), post(PATH).contentType("application/json").content("{}"),
                    post("/graphs/modern/schema/rollback").header(HttpExecutions.HEADER, id)
                            .contentType("application/json").content("{}"),
                    put(endpoint(UUID.randomUUID().toString())).contentType("application/json")
                            .content("{\"path\":\"" + PATH + "\"}")))
                mvc.perform(request.header(HttpHeaders.AUTHORIZATION, basic()))
                        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("METADATA_READER_NOT_READY"));
            mvc.perform(get(endpoint(id)).header(HttpHeaders.AUTHORIZATION, basic())).andExpect(status().isOk());
            mvc.perform(get(endpoint(id) + "/summary").header(HttpHeaders.AUTHORIZATION, basic())).andExpect(status().isOk());
            mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, basic()).header(HttpExecutions.HEADER, id)
                            .contentType("application/json").content("{"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
            mvc.perform(post(endpoint(id) + "/cancel").header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
            verifyNoInteractions(context.getBean(GraphService.class));
            // 只恢复独立夹具注入的故障；产品检查不会改写要求，也没有降级入口。
            Files.write(marker, valid);
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!gate.accepting() && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(gate.accepting());
            mvc.perform(get(RuntimeCapabilitiesController.PATH).header(HttpHeaders.AUTHORIZATION, basic()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("READY"));
            assertTrue(MetadataMaintenance.fileStatus(root).frozen());
        });
    }
}
