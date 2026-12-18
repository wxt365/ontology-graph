package org.ontograph.observability;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.*;

class QueryDiagnosticLimitsTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(QueryDiagnosticLimits.class)
    static class Properties {}

    @Test void configuration_defaultOverrideZeroAndInvalidValues_areCheckedAtStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.run(context -> assertEquals(128, context.getBean(QueryDiagnosticLimits.class).maxDetailLayers()));
        for (String value : new String[] { "0", "256" })
            runner.withPropertyValues("graph.diagnostics.max-detail-layers=" + value).run(context -> {
                assertNull(context.getStartupFailure());
                assertEquals(Integer.parseInt(value), context.getBean(QueryDiagnosticLimits.class).maxDetailLayers());
            });
        for (String value : new String[] { "-1", "1.5", "2147483648", "invalid" })
            runner.withPropertyValues("graph.diagnostics.max-detail-layers=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
    }

    @Test void statements_configurationBindsIndependently_andRejectsInvalidLimits() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.run(context -> {
            assertEquals(128, context.getBean(QueryDiagnosticLimits.class).maxDetailStatements());
            assertFalse(context.getBean(QueryDiagnosticLimits.class).sqlCorrelationEnabled());
        });
        runner.withPropertyValues("graph.diagnostics.sql-correlation-enabled=true")
                .run(context -> assertTrue(context.getBean(QueryDiagnosticLimits.class).sqlCorrelationEnabled()));
        for (String value : new String[] { "0", "256" })
            runner.withPropertyValues("graph.diagnostics.max-detail-statements=" + value).run(context -> {
                assertNull(context.getStartupFailure());
                var limits = context.getBean(QueryDiagnosticLimits.class);
                assertEquals(128, limits.maxDetailLayers());
                assertEquals(Integer.parseInt(value), limits.maxDetailStatements());
            });
        for (String value : new String[] { "-1", "1.5", "2147483648", "invalid" })
            runner.withPropertyValues("graph.diagnostics.max-detail-statements=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
    }
}
