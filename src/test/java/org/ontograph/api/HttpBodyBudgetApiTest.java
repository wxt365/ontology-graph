package org.ontograph.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.WorkbenchService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用Spring选择正式构造器，验证四组REST入口共用绑定的请求体预算。 */
class HttpBodyBudgetApiTest {
    @Test void configuredBudget_isSharedByGraphWorkbenchDashboardAndExploration() throws Exception {
        var graphs = mock(GraphService.class);
        var workbench = mock(WorkbenchService.class);
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            new ApplicationContextRunner()
                    .withUserConfiguration(GraphController.class, WorkbenchController.class, WorkbenchRequests.class,
                            DraftController.class, PublicationController.class, QueryAssetController.class, DefaultDashboardController.class,
                            DashboardController.class, ExplorationController.class)
                    .withBean(GraphService.class, () -> graphs)
                    .withBean(WorkbenchService.class, () -> workbench)
                    .withBean(ObjectMapper.class, ObjectMapper::new)
                    .withBean(Validator.class, validators::getValidator)
                    .withBean(HttpExecutions.class, () -> new HttpExecutions(8, 30000, 120000))
                    .withBean(HttpAuthProperties.class, () -> mock(HttpAuthProperties.class))
                    .withPropertyValues("graph.http.request.max-body-bytes=128B")
                    .run(context -> {
                        assertNull(context.getStartupFailure());
                        // Spring会调用图服务的启动校验；下面只核对HTTP请求没有进入业务执行。
                        verify(graphs).verifyDoris();
                        clearInvocations(graphs, workbench);
                        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(GraphController.class),
                                        context.getBean(WorkbenchController.class), context.getBean(DashboardController.class),
                                        context.getBean(DraftController.class), context.getBean(PublicationController.class),
                                        context.getBean(QueryAssetController.class), context.getBean(DefaultDashboardController.class),
                                        context.getBean(ExplorationController.class))
                                .setControllerAdvice(new GraphErrors()).build();
                        for (String path : new String[] { "/graphs/modern/schema", "/workbench/api/graphs/modern/draft",
                                "/workbench/api/graphs/modern/dashboard", "/workbench/api/graphs/modern/queries/id",
                                "/workbench/api/graphs/modern/dashboards/default" })
                            mvc.perform(put(path).contentType("application/json").content(" ".repeat(129)))
                                    .andExpect(status().isPayloadTooLarge())
                                    .andExpect(jsonPath("$.code").value("BODY_TOO_LARGE"));
                        for (String path : new String[] { "/graphs/modern/query", "/workbench/api/graphs/modern/publications/id",
                                "/workbench/api/graphs/modern/exploration/vertex" })
                            mvc.perform(post(path).contentType("application/json").content(" ".repeat(129)))
                                    .andExpect(status().isPayloadTooLarge())
                                    .andExpect(jsonPath("$.message").value("JSON请求体超过上限：限制=128字节"));
                        verifyNoInteractions(graphs, workbench);
                    });
        }
    }
}
