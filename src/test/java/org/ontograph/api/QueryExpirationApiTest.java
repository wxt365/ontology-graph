package org.ontograph.api;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchService;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 对照读取、检查、执行与固定卡片，验证到期不被包装为404、400或未知错误。
 */
class QueryExpirationApiTest {
    private static final String ID = "00000000-0000-4000-8000-000000000001";
    private static final String QUERY = "/workbench/api/graphs/example/queries/" + ID;

    @Test
    void query_expiredMissingAndCorruptRevisions_keepDistinctHttpErrors() throws Exception {
        var service = mock(WorkbenchService.class);
        var graphs = mock(GraphService.class);
        var json = new ObjectMapper();
        when(service.queryAsset("example", ID, 2L)).thenThrow(new QueryAssets.RevisionExpired());
        when(service.queryAsset("example", ID, 3L)).thenThrow(new IOException("不输出内部存储内容"));
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var mvc = MockMvcBuilders.standaloneSetup(new QueryAssetController(service,
                            new WorkbenchRequests(json, validators.getValidator(), HttpRequestLimits.DEFAULT),
                            new HttpExecutions(8, 30000, 120000)))
                    .setControllerAdvice(new GraphErrors()).build();
            mvc.perform(get(QUERY).param("revision", "2"))
                    .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("QUERY_REVISION_EXPIRED"));
            mvc.perform(get(QUERY).param("revision", "4"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("QUERY_ASSET_NOT_FOUND"));
            mvc.perform(get(QUERY).param("revision", "3"))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("IO_ERROR"));
            verifyNoInteractions(graphs);
        }
    }

    @Test
    void queryAndCardRun_expirationIsGoneAcrossAllSavedRevisionEntryPoints() throws Exception {
        var service = mock(WorkbenchService.class);
        var graphs = mock(GraphService.class);
        var json = new ObjectMapper();
        when(service.inspectQuery(eq("example"), eq(ID), eq(2L), eq(1L), isNull()))
                .thenThrow(new QueryAssets.RevisionExpired());
        when(service.executeQuery(eq("example"), eq(ID), eq(2L), eq(1L), isNull(), isNull()))
                .thenThrow(new QueryAssets.RevisionExpired());
        when(service.executeCard(eq("example"), eq("default"), eq("a"), eq(1L), isNull()))
                .thenThrow(new QueryAssets.RevisionExpired());
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var executions = new HttpExecutions(8, 30000, 120000);
            var mvc = MockMvcBuilders.standaloneSetup(new QueryAssetController(service,
                            new WorkbenchRequests(json, validators.getValidator(), HttpRequestLimits.DEFAULT),
                            executions),
                            new DashboardController(service, json, validators.getValidator(), executions))
                    .setControllerAdvice(new GraphErrors()).build();
            for (String action : new String[]{"inspect", "execute"}) {
                mvc.perform(post(QUERY + "/" + action).contentType("application/json")
                                .content("{\"revision\":2,\"mappingVersion\":1}"))
                        .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("QUERY_REVISION_EXPIRED"));
            }
            mvc.perform(post("/workbench/api/graphs/example/dashboards/default/cards/a/execute")
                            .contentType("application/json").content("{\"expectedRevision\":1}"))
                    .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("QUERY_REVISION_EXPIRED"));
            verifyNoInteractions(graphs);
        }
    }
}
