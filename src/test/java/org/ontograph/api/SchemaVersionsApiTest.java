package org.ontograph.api;

import java.io.IOException;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.ontograph.api.vo.response.SchemaVersionsResponse;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SchemaVersionsApiTest {
    private final GraphService service = mock(GraphService.class);
    private ValidatorFactory validators;
    private MockMvc mvc;
    private String schema;

    @BeforeEach
    void setup() throws Exception {
        validators = Validation.buildDefaultValidatorFactory();
        mvc = MockMvcBuilders.standaloneSetup(new GraphController(service, new ObjectMapper(), validators.getValidator()))
                .setControllerAdvice(new GraphErrors()).build();
        schema = Files.readString(Path.of("examples/modern/schema.json"));
    }

    @AfterEach
    void close() {
        validators.close();
    }

    @Test
    void publish_versionPrecondition_passesExactLongWithoutChangingLegacyBody() throws Exception {
        mvc.perform(put("/graphs/example/schema").param("expectedVersion", "0").contentType("application/json").content(schema)).andExpect(status().isOk());
        verify(service).publish(eq("example"), any(Schema.class), eq(0L));
        mvc.perform(put("/graphs/example/schema").contentType("application/json").content(schema)).andExpect(status().isOk());
        verify(service).publish(eq("example"), any(Schema.class));
    }

    @Test
    void publish_invalidPrecondition_rejectsBeforeService() throws Exception {
        for (String value : List.of("", "-1", "1.5", "true", "9223372036854775808", " 1", "1,2"))
            mvc.perform(put("/graphs/example/schema").param("expectedVersion", value).contentType("application/json").content(schema))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SCHEMA"));
        mvc.perform(put("/graphs/example/schema").param("expectedVersion", "1", "1").contentType("application/json").content(schema)).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void versions_defaultAndExplicitCursor_returnsBoundedSummaryAndNullableNextCursor() throws Exception {
        when(service.schemaVersions("example", null, 20)).thenReturn(new SchemaVersionsResponse(4,
                List.of(new SchemaVersionsResponse.Version(4, true), new SchemaVersionsResponse.Version(3, false)), 3L));
        mvc.perform(get("/graphs/example/schema/versions")).andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(4)).andExpect(jsonPath("$.versions[0].current").value(true))
                .andExpect(jsonPath("$.versions[0].schema").doesNotExist()).andExpect(jsonPath("$.nextBeforeVersion").value(3));
        when(service.schemaVersions("example", 3L, 1)).thenReturn(new SchemaVersionsResponse(4,
                List.of(new SchemaVersionsResponse.Version(2, false)), null));
        mvc.perform(get("/graphs/example/schema/versions").param("beforeVersion", "3").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nextBeforeVersion").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void versions_invalidCursorOrLimit_rejectsBeforeService() throws Exception {
        for (String value : List.of("", "0", "-1", "1.5", "9223372036854775808", "bad"))
            mvc.perform(get("/graphs/example/schema/versions").param("beforeVersion", value)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_SCHEMA_VERSION"));
        for (String value : List.of("", "0", "101", "-1", "1.5", "bad"))
            mvc.perform(get("/graphs/example/schema/versions").param("limit", value)).andExpect(status().isBadRequest());
        for (String value : List.of("0", "-1", "1.5", "9223372036854775808", "bad"))
            mvc.perform(get("/graphs/example/schema/versions/" + value)).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void version_readsHistoricalSchemaWithoutChangingCurrent() throws Exception {
        var historical = new GraphService.PublishedSchema(2, Schema.load(Path.of("examples/modern/schema.json")), "example");
        when(service.schemaVersion("example", 2)).thenReturn(historical);
        mvc.perform(get("/graphs/example/schema/versions/2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2)).andExpect(jsonPath("$.schema.vertices.person").exists()).andExpect(jsonPath("$.graph").doesNotExist());
        verify(service).schemaVersion("example", 2);
        verifyNoMoreInteractions(service);
    }

    @Test
    void rollback_invalidJsonTypesAndRequiredVersions_rejectsBeforeService() throws Exception {
        for (String body : List.of("", "{", "[]", "{} {}", "{\"version\":\"1\",\"expectedVersion\":2}",
                "{\"version\":1.5,\"expectedVersion\":2}", "{\"version\":1,\"expectedVersion\":true}",
                "{\"version\":1,\"version\":2,\"expectedVersion\":2}", "{\"version\":1,\"expectedVersion\":2,\"unknown\":1}"))
            mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        for (String body : List.of("null", "{}", "{\"version\":1}", "{\"expectedVersion\":2}", "{\"version\":0,\"expectedVersion\":2}", "{\"version\":1,\"expectedVersion\":0}"))
            mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SCHEMA_ROLLBACK"));
        mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content(" ".repeat(1024 * 1024 + 1)))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/graphs/example/schema/rollback").contentType("text/plain").content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        verifyNoInteractions(service);
    }

    @Test
    void rollback_successReturnsNewVersion_andMetadataFailuresKeepSpecificHttpContracts() throws Exception {
        when(service.rollback("example", 1, 2)).thenReturn(new GraphService.PublishedSchema(3, Schema.load(Path.of("examples/modern/schema.json"))));
        mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content("{\"version\":1,\"expectedVersion\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
        for (var reason : MetadataFailure.Reason.values()) {
            doThrow(new MetadataFailure(reason, "状态说明")).when(service).rollback("example", 1, 2);
            int code = switch (reason) {
                case GRAPH_NOT_FOUND, VERSION_NOT_FOUND -> 404;
                case VERSION_CONFLICT -> 409;
                case STORE_BUSY, STORE_UNAVAILABLE, STORE_FROZEN -> 503;
            };
            mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content("{\"version\":1,\"expectedVersion\":2}"))
                    .andExpect(status().is(code)).andExpect(jsonPath("$.code").value(reason == MetadataFailure.Reason.STORE_BUSY ? "SCHEMA_BUSY" : reason.name()));
        }
    }

    @Test
    void rollback_backendAndStorageFailure_doNotExposePrivateDetails() throws Exception {
        for (Exception failure : List.of(new IOException("private/path"), new SQLException("private SQL"), new IllegalArgumentException("历史列已不存在"))) {
            doThrow(failure).when(service).rollback("example", 1, 2);
            int code = failure instanceof IOException ? 500 : failure instanceof SQLException ? 502 : 400;
            mvc.perform(post("/graphs/example/schema/rollback").contentType("application/json").content("{\"version\":1,\"expectedVersion\":2}"))
                    .andExpect(status().is(code)).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
        }
    }
}
