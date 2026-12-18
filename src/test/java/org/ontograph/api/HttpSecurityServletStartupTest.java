package org.ontograph.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.ClusterRoutingFilter;
import org.ontograph.security.HttpSecurityConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import static org.junit.jupiter.api.Assertions.*;

/** 实际启动Servlet容器，避免MockServletContext遗漏容器初始化和过滤器注册阶段。 */
class HttpSecurityServletStartupTest {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    @Import(HttpSecurityConfiguration.class)
    @ImportAutoConfiguration({JacksonAutoConfiguration.class, ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, SecurityFilterAutoConfiguration.class})
    static class TestConfiguration {
        @Bean
        @ConditionalOnProperty(name = "graph.cluster.enabled", havingValue = "true")
        ClusterRoutingFilter routing() {
            // 未认证请求应在进入路由前被拦截，因此本测试无需装配元数据库。
            return new ClusterRoutingFilter(new ClusterProperties(true, "node-a", Map.of(
                    "node-a", URI.create("http://127.0.0.1:18080"),
                    "node-b", URI.create("http://127.0.0.1:18081")),
                    1000, 15000, 3600000, 60000, 60000, 8),
                    null, null, null, null, new ObjectMapper());
        }
    }

    @Test
    void startup_noStandaloneReader_startsAndKeepsAuthentication() throws Exception {
        verifyStartup(false);
    }

    @Test
    void startup_clusterMode_startsWithoutStandaloneFilterAndKeepsAuthentication() throws Exception {
        verifyStartup(true);
    }

    private void verifyStartup(boolean clustered) throws Exception {
        // 用真实SpringApplication创建ServletContext；ContextRunner默认提供的Mock上下文不能验证容器链。
        try (var context = new SpringApplicationBuilder(TestConfiguration.class).web(WebApplicationType.SERVLET)
                .run("--spring.config.location=optional:classpath:/security-startup-test.yml",
                        "--server.address=127.0.0.1", "--server.port=0", "--management.server.address=127.0.0.1",
                        "--management.server.port=8081", "--graph.http.username=test-user",
                        "--graph.http.password=test-only-password", "--graph.cluster.enabled=" + clustered)) {
            context.getBeansOfType(FilterRegistrationBean.class).values().forEach(registration -> {
                assertNotNull(registration.getFilter());
                assertFalse(registration.isEnabled(), "业务过滤器只能由认证链运行");
            });
            var server = (ServletWebServerApplicationContext) context;
            try (var client = HttpClient.newHttpClient()) {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + server.getWebServer().getPort() + "/graphs/modern/schema"))
                        .timeout(Duration.ofSeconds(5)).build();
                assertEquals(401, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            }
        }
    }
}
