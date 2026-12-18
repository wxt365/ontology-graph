package org.ontograph.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementServerProperties;
import org.springframework.boot.actuate.endpoint.web.WebServerNamespace;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationConverter;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.filter.CompositeFilter;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.ontograph.cluster.ClusterRoutingFilter;
import org.ontograph.cluster.StandaloneReaderFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * 使用 Spring Security 处理认证与上下文隔离；所有业务 HTTP 路由共享单服务账号。
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableConfigurationProperties({HttpAuthProperties.class, ServerProperties.class, ManagementServerProperties.class})
public class HttpSecurityConfiguration {
    @Bean
    AuthenticationManager httpAuthenticationManager(HttpAuthProperties properties, ServerProperties server,
                                                    ManagementServerProperties management, ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries) {
        properties.validate(server, management);
        var encoder = new BCryptPasswordEncoder(10);
        String configuredUsername = properties.getUsername();
        String hash = properties.authenticationEnabled() ? encoder.encode(properties.getPassword()) : null;
        // 显式管理单服务账号，关闭 Boot 默认用户生成；用户名区分大小写。
        UserDetailsService users = username -> {
            if (hash == null || !configuredUsername.equals(username))
                throw new UsernameNotFoundException("HTTP 认证失败");
            // ProviderManager 会清除返回主体中的凭据，不能在多个请求间复用同一个 UserDetails。
            return User.withUsername(username).password(hash).roles("SERVICE").build();
        };
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return new CachedHttpAuthentication(new ProviderManager(provider), properties.getAuthenticationCacheMillis(),
                registries.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new));
    }

    @Bean
    AuthenticationEntryPoint httpAuthenticationEntryPoint(ObjectMapper json) {
        return (request, response, failure) -> {
            response.setStatus(401);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"OntoGraph\", charset=\"UTF-8\"");
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            json.writeValue(response.getOutputStream(), Map.of("code", "UNAUTHORIZED", "message", "HTTP 认证失败"));
        };
    }

    @Bean
    @Order(1)
    SecurityFilterChain managementHttpSecurity(HttpSecurity http) throws Exception {
        // 仅在独立回环运维上下文放行健康、指标和无原文的查询摘要。
        stateless(http);
        http.securityMatcher(new AndRequestMatcher(request -> WebServerNamespace.MANAGEMENT.getValue().equals(
                        WebServerApplicationContext.getServerNamespace(WebApplicationContextUtils
                                .getRequiredWebApplicationContext(request.getServletContext()))),
                        EndpointRequest.to("health", "prometheus", "graphqueries", "graphcluster")))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain businessHttpSecurity(HttpSecurity http, HttpAuthProperties properties,
                                             AuthenticationManager manager, AuthenticationEntryPoint entryPoint,
                                             ObjectProvider<ClusterRoutingFilter> routing,
                                             ObjectProvider<StandaloneReaderFilter> reader) throws Exception {
        stateless(http);
        http.authenticationManager(manager)
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint))
                .authorizeHttpRequests(authorize -> {
                    // ERROR 分派由容器产生，避免原有 4xx/5xx 响应被再次认证后改写为 401。
                    authorize.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    // 仅放行固定静态入口，不能用 /workbench/** 绕过工作台 API 的认证。
                    authorize.requestMatchers(org.springframework.http.HttpMethod.GET,
                            "/workbench", "/workbench/", "/workbench/index.html", "/workbench/assets/**",
                            "/workbench/api/bootstrap").permitAll();
                    if (properties.authenticationEnabled()) authorize.anyRequest().authenticated();
                    else authorize.anyRequest().permitAll();
                });
        if (properties.authenticationEnabled()) http.httpBasic(basic -> basic.authenticationEntryPoint(entryPoint)
                .withObjectPostProcessor(new ObjectPostProcessor<BasicAuthenticationFilter>() {
                    @Override
                    public <O extends BasicAuthenticationFilter> O postProcess(O filter) {
                        var converter = new BasicAuthenticationConverter();
                        converter.setCredentialsCharset(StandardCharsets.UTF_8);
                        filter.setAuthenticationConverter(request -> {
                            var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
                            if (!headers.hasMoreElements()) return null;
                            String header = headers.nextElement();
                            if (headers.hasMoreElements() || header.length() > 4096)
                                throw new BadCredentialsException("HTTP 认证失败");
                            var token = converter.convert(request);
                            if (token != null && (token.getName().getBytes(StandardCharsets.UTF_8).length > HttpAuthProperties.MAX_USERNAME_BYTES
                                    || token.getCredentials().toString().getBytes(StandardCharsets.UTF_8).length > HttpAuthProperties.MAX_PASSWORD_BYTES))
                                throw new BadCredentialsException("HTTP 认证失败");
                            return token;
                        });
                        return filter;
                    }
                }));
        routing.ifAvailable(filter -> http.addFilterAfter(filter, AuthorizationFilter.class));
        reader.ifAvailable(filter -> http.addFilterAfter(filter, AuthorizationFilter.class));
        return http.build();
    }

    /**
     * 只在认证及授权之后运行路由，禁止Boot将同一过滤器再注册到认证之前。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "graph.cluster.enabled", havingValue = "true")
    FilterRegistrationBean<ClusterRoutingFilter> clusterFilterRegistration(ClusterRoutingFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    FilterRegistrationBean<Filter> readerFilterRegistration(ObjectProvider<StandaloneReaderFilter> reader) {
        // 不用ConditionalOnBean依赖扫描顺序；MVC切片或集群模式可以没有此过滤器。
        var filter = reader.getIfAvailable();
        // 容器在判断enabled之前读取过滤器描述；缺席时使用空组合过滤器，注册仍保持禁用。
        // 不能返回null：Boot按声明类型收集初始化器时会将NullBean判为类型不匹配。
        var registration = new FilterRegistrationBean<Filter>(filter == null ? new CompositeFilter() : filter);
        registration.setEnabled(false);
        return registration;
    }

    private static void stateless(HttpSecurity http) throws Exception {
        http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable()).csrf(csrf -> csrf.disable())
                .formLogin(form -> form.disable()).logout(logout -> logout.disable());
    }
}
