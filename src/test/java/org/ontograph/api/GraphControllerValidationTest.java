package org.ontograph.api;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.ontograph.api.vo.response.QualityCheckResponse;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.quality.DataQuality;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GraphControllerValidationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final GraphService service = mock(GraphService.class);
    private ValidatorFactory validators;
    private MockMvc mvc;
    private String schema;

    @BeforeEach
    void setup() throws Exception {
        validators = Validation.buildDefaultValidatorFactory();
        mvc = MockMvcBuilders.standaloneSetup(new GraphController(service, json, validators.getValidator()))
                .setControllerAdvice(new GraphErrors()).build();
        schema = Files.readString(Path.of("examples/modern/schema.json"));
    }

    @AfterEach
    void closeValidator() {
        validators.close();
    }

    @Test
    void publish_invalidJson_rejectsBeforeService() throws Exception {
        for (String body : List.of("", "{", "[]", schema + " {}",
                schema.replace("\"vertices\"", "\"vertices\":{},\"vertices\""),
                schema.replace("\"table\":\"people\"", "\"table\":123"),
                schema.replace("\"id\":\"person_id\"", "\"id\":false"),
                schema.replace("\"vertices\"", "\"unknown\""))) {
            mvc.perform(put("/graphs/modern/schema").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        }
        verifyNoInteractions(service);
    }

    @Test
    void publish_missingSourceOnEitherKind_reportsTheLabelBeforeService() throws Exception {
        for (String kind : List.of("vertices", "edges")) {
            var body = json.readTree(schema);
            var element = body.path(kind).properties().iterator().next();
            ((com.fasterxml.jackson.databind.node.ObjectNode) element.getValue()).remove(List.of("catalog", "database"));
            mvc.perform(put("/graphs/modern/schema?expectedVersion=0").contentType("application/json")
                            .content(json.writeValueAsBytes(body)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_SCHEMA"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(kind + "." + element.getKey())));
        }
        verifyNoInteractions(service);
    }

    @Test
    void publish_invalidSchema_returnsSpecificFieldBeforeService() throws Exception {
        for (var input : List.of(
                List.of("null", "schema"),
                List.of("{}", "vertices"),
                List.of("{\"vertices\":{},\"edges\":{}}", "vertices"),
                List.of(schema.replace("\"table\":\"people\"", "\"table\":\"\""), "vertices.person.table"),
                List.of(schema.replace("\"id\":\"person_id\"", "\"id\":null"), "vertices.person.id"),
                List.of(schema.replace("\"from\":\"person\"", "\"from\":\"absent\""), "edges."),
                List.of(schema.replace("\"src\":\"source_id\"", "\"src\":null"), ".src"),
                List.of(schema.replace("\"name\":\"full_name\"", "\"name\":null"), "vertices.person.properties.name"),
                List.of("{\"vertices\":{\"P\":null},\"edges\":{}}", "vertices.P"),
                List.of(schema.replace("\"vertices\":", "\"identityLabels\":{\"person\":\"person\"},\"vertices\":"),
                        "identityLabels.person"),
                List.of(schema.replace("\"table\":\"people\"", "\"from\":\"person\",\"table\":\"people\""),
                        "vertices.person"))) {
            var result = mvc.perform(put("/graphs/modern/schema").contentType("application/json").content(input.get(0)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SCHEMA"))
                    .andReturn();
            assertTrue(json.readTree(result.getResponse().getContentAsByteArray()).get("message").asText()
                    .contains(input.get(1)));
        }
        verifyNoInteractions(service);
    }

    @Test
    void query_invalidStructureOrEmptyCypher_rejectsBeforeMappingLookup() throws Exception {
        for (String body : List.of("{\"cypher\":123}", "{\"cypher\":true}", "{\"cypher\":[],\"parameters\":{}}",
                "{\"cypher\":\"MATCH (n) RETURN count(n)\",\"parameters\":[]}",
                "{\"cypher\":\"MATCH (n) RETURN count(n)\",\"typo\":1}")) {
            mvc.perform(post("/graphs/modern/query").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        }
        for (String body : List.of("null", "{}", "{\"cypher\":null}", "{\"cypher\":\"   \"}",
                json.writeValueAsString(java.util.Map.of("cypher", "x".repeat(65537))))) {
            mvc.perform(post("/graphs/modern/query").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_QUERY"));
        }
        verifyNoInteractions(service);
    }

    @Test
    void checkQuality_invalidTypesAndBudgets_rejectBeforeMappingLookup() throws Exception {
        for (String body : List.of("", "[]", "{} {}", "{\"timeoutMs\":\"5000\"}", "{\"timeoutMs\":1.5}",
                "{\"maxExamples\":true}", "{\"checks\":[0]}", "{\"checks\":[\"UNKNOWN\"]}", "{\"vertices\":[1]}",
                "{\"unknown\":1}", "{\"maxChecks\":1,\"maxChecks\":2}"))
            mvc.perform(post("/graphs/modern/quality/check").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_JSON"));
        for (String body : List.of("null", "{\"timeoutMs\":99}", "{\"timeoutMs\":60001}", "{\"maxExamples\":21}",
                "{\"maxChecks\":0}", "{\"vertices\":[\"../outside\"]}", "{\"checks\":[]}", "{\"checks\":[null]}"))
            mvc.perform(post("/graphs/modern/quality/check").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_QUALITY_CHECK"));
        mvc.perform(post("/graphs/modern/quality/check").contentType("text/plain").content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/graphs/modern/quality/check").contentType("application/json").content(" ".repeat(1024 * 1024 + 1)))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(service);
    }

    @Test
    void checkQuality_incompleteReport_keepsNullValidityAndUnknownCounts() throws Exception {
        var published = new GraphService.PublishedSchema(7, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(published));
        var check = new DataQuality.Check(DataQuality.Target.VERTEX, "person", DataQuality.Rule.NULL_ID,
                DataQuality.Status.TIMED_OUT, null, DataQuality.Unit.ROWS, List.of(), false, "QUERY_TIMEOUT");
        when(service.checkQuality(eq(published), any())).thenReturn(new QualityCheckResponse(7, false, null, 1, 0, 5001, List.of(check)));
        mvc.perform(post("/graphs/modern/quality/check").contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(7))
                .andExpect(jsonPath("$.complete").value(false)).andExpect(jsonPath("$.valid").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.checks[0].status").value("TIMED_OUT"))
                .andExpect(jsonPath("$.checks[0].violations").value(org.hamcrest.Matchers.nullValue()));
        verify(service).checkQuality(eq(published), eq(new DataQuality.Options(null, null, null, 5000, 5, 128)));
    }

    @Test
    void checkQuality_unknownGraphOrScope_returnsExplicitError() throws Exception {
        when(service.schema("missing")).thenReturn(Optional.empty());
        mvc.perform(post("/graphs/missing/quality/check").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("GRAPH_NOT_FOUND"));
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(published));
        when(service.checkQuality(eq(published), any())).thenThrow(new IllegalArgumentException("未定义的顶点标签 missing"));
        mvc.perform(post("/graphs/modern/quality/check").contentType("application/json").content("{\"vertices\":[\"missing\"]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_QUALITY_CHECK"));
    }

    @Test
    void publish_unsupportedContentTypeOrOversize_rejectsBeforeService() throws Exception {
        mvc.perform(put("/graphs/modern/schema").contentType("text/plain").content(schema))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(put("/graphs/modern/schema").contentType("application/json").content(" ".repeat(1024 * 1024 + 1)))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("BODY_TOO_LARGE"));
        verifyNoInteractions(service);
    }

    @Test
    void publish_validSchema_invokesService() throws Exception {
        when(service.publish(eq("modern"), any(), eq(0L))).thenReturn(new GraphService.PublishedSchema(1,
                Schema.load(Path.of("examples/modern/schema.json"))));
        mvc.perform(put("/graphs/modern/schema?expectedVersion=0").contentType("application/json").content(schema))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        verify(service).publish(eq("modern"), any(), eq(0L));
        verifyNoMoreInteractions(service);
    }

    @Test
    void query_validRequest_preservesResultContract() throws Exception {
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(published));
        when(service.query(eq(published), any(), any(), any(), anyString()))
                .thenReturn(new GraphService.Result(1, List.of("n"), List.of(List.of(4)), false));
        mvc.perform(post("/graphs/modern/query").contentType("application/json")
                        .content("{\"cypher\":\"MATCH (p:person) RETURN count(p) AS n\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.columns[0]").value("n"))
                .andExpect(jsonPath("$.rows[0][0]").value(4)).andExpect(jsonPath("$.truncated").value(false));
    }

    @Test
    void query_resultLimit_returnsExplicitErrorWithoutPartialRows() throws Exception {
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        var error = assertThrows(Query.ResultLimit.class, () ->
                new Query.ResultBudget(new Query.ExecutionLimits(30, 8, 16)).addRow(List.of("abcdef")));
        when(service.schema("modern")).thenReturn(Optional.of(published));
        when(service.query(eq(published), any(), any(), any(), anyString())).thenThrow(error);
        mvc.perform(post("/graphs/modern/query").contentType("application/json")
                        .content("{\"cypher\":\"MATCH (p:person) RETURN p.name\"}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("RESULT_LIMIT"))
                .andExpect(jsonPath("$.message").value(error.getMessage()))
                .andExpect(jsonPath("$.rows").doesNotExist());
    }

    @Test
    void query_busy_returnsServiceUnavailable() throws Exception {
        var published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        when(service.schema("modern")).thenReturn(Optional.of(published));
        when(service.query(eq(published), any(), any(), any(), anyString())).thenThrow(new Query.Busy());
        mvc.perform(post("/graphs/modern/query").contentType("application/json")
                        .content("{\"cypher\":\"MATCH (p:person) RETURN p.name\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("QUERY_BUSY"));
    }
}
