package org.ontograph.api;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.unit.DataSize;

import static org.junit.jupiter.api.Assertions.*;

class HttpRequestLimitsTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(HttpRequestLimits.class)
    static class Properties {}

    @Test void configuration_defaultOverrideAndInvalidValues_areCheckedAtStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.run(context -> assertEquals(1024 * 1024, context.getBean(HttpRequestLimits.class).bytes()));
        runner.withPropertyValues("graph.http.request.max-body-bytes=2MB").run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(2 * 1024 * 1024, context.getBean(HttpRequestLimits.class).bytes());
        });
        for (String value : new String[] { "0B", "-1MB", "2147483647B", "1.5MB", "invalid", "999999999999999999GB" })
            runner.withPropertyValues("graph.http.request.max-body-bytes=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
    }

    @Test void read_knownAndUnknownLength_enforceActualUtf8BytesAndAcceptBoundary() throws Exception {
        var limits = new HttpRequestLimits(DataSize.ofBytes(6));
        for (boolean known : new boolean[] { true, false }) {
            var request = new MockHttpServletRequest() {
                @Override public long getContentLengthLong() {
                    return known ? super.getContentLengthLong() : -1;
                }
            };
            request.setContent("中文".getBytes(StandardCharsets.UTF_8));
            assertEquals(6, limits.read(request).length);
            request.setContent("中文字".getBytes(StandardCharsets.UTF_8));
            var error = assertThrows(GraphController.Failure.class, () -> limits.read(request));
            assertEquals(413, error.status);
            assertEquals("BODY_TOO_LARGE", error.code);
            assertTrue(error.getMessage().contains("限制=6字节"));
        }
        var request = new MockHttpServletRequest();
        request.setContent(new byte[1024 * 1024 + 1]);
        assertThrows(GraphController.Failure.class, () -> HttpRequestLimits.DEFAULT.read(request));
        assertEquals(1024 * 1024 + 1,
                new HttpRequestLimits(DataSize.ofMegabytes(2)).read(request).length);
    }
}
