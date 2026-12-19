package org.ontograph.cluster;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.apache.hc.client5.http.config.*;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.*;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.ExecutionReserveRequest;
import org.ontograph.metadata.*;
import org.ontograph.metadata.storage.ClusterRepository;

/**
 * 认证之后按已登记所有者单次转发；禁止自动重试、重定向及客户端指定目标URL。
 */
@Component
@ConditionalOnProperty(name = "graph.cluster.enabled", havingValue = "true")
public final class ClusterRoutingFilter extends OncePerRequestFilter {
    public static final String REGISTERED = ClusterRoutingFilter.class.getName() + ".registered";
    private static final String HOP = "X-Ontograph-Cluster-Hop";
    private static final String UUID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Pattern EXECUTION = Pattern.compile("/workbench/api/graphs/([a-z][a-z0-9-]{0,63})/executions/(" + UUID_PATTERN + ")(?:/(summary|cancel))?");
    private static final Pattern GRAPH = Pattern.compile("/(?:graphs|workbench/api/graphs)/([a-z][a-z0-9-]{0,63})(?:/.*)?");
    private final ClusterProperties properties;
    private final org.ontograph.api.HttpRequestLimits requestLimits;
    private final ClusterLifecycle lifecycle;
    private final HttpExecutions executions;
    private final InstanceIdentity identity;
    private final WorkAdmission admission;
    private final ObjectMapper json;
    private final CloseableHttpClient client;
    private final Semaphore slots;
    private final Semaphore controlSlots;
    private final ScheduledExecutorService deadlines;
    private final java.util.concurrent.atomic.AtomicInteger selection = new java.util.concurrent.atomic.AtomicInteger();

    public ClusterRoutingFilter(ClusterProperties properties, ClusterLifecycle lifecycle, HttpExecutions executions,
                                InstanceIdentity identity, WorkAdmission admission, ObjectMapper json) {
        this(properties, lifecycle, executions, identity, admission, json, org.ontograph.api.HttpRequestLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ClusterRoutingFilter(ClusterProperties properties, ClusterLifecycle lifecycle, HttpExecutions executions,
            InstanceIdentity identity, WorkAdmission admission, ObjectMapper json,
            org.ontograph.api.HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.properties = properties;
        this.lifecycle = lifecycle;
        this.executions = executions;
        this.identity = identity;
        this.admission = admission;
        this.json = Schema.strictMapper(json);
        slots = new Semaphore(properties.maxForwarded());
        controlSlots = new Semaphore(properties.maxForwarded());
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(properties.maxForwarded() * 2)
                .setMaxConnPerRoute(properties.maxForwarded() * 2).setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(3000)).setSocketTimeout(Timeout.ofMilliseconds(properties.proxyTimeoutMs())).build()).build();
        client = HttpClients.custom().setConnectionManager(manager).disableAutomaticRetries().disableRedirectHandling()
                .disableCookieManagement().disableContentCompression().setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofMilliseconds(1000)).setResponseTimeout(Timeout.ofMilliseconds(properties.proxyTimeoutMs())).build()).build();
        deadlines = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "ontograph-cluster-proxy-deadlines");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/cluster/ready") || path.equals("/cluster/live")
                || path.equals(org.ontograph.api.RuntimeCapabilitiesController.PATH)
                || path.startsWith("/actuator/") || path.equals("/workbench") || path.equals("/workbench/")
                || path.equals("/workbench/index.html") || path.startsWith("/workbench/assets/") || path.equals("/workbench/api/bootstrap");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws IOException, ServletException {
        try {
            route(request, response, chain);
        } catch (ClusterFailure error) {
            error(response, error.status(), error.code(), error.getMessage());
        } catch (MetadataFailure failure) {
            error(response, 503, failure.reason() == MetadataFailure.Reason.STORE_BUSY ? "SCHEMA_BUSY" : failure.reason().name(), failure.getMessage());
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            error(response, 400, "INVALID_EXECUTION_REQUEST", "执行预留JSON类型、字段或结构不合法");
        }
    }

    private void route(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws IOException, ServletException {
        String hint = single(request, HttpExecutions.INSTANCE_HEADER), id = single(request, HttpExecutions.HEADER), hop = single(request, HOP);
        if (hint != null) validateId(hint);
        if (id != null) validateId(id);
        if (hop != null && !hop.equals("1")) throw new ClusterFailure(400, "INVALID_CLUSTER_HOP", "路由标识不合法");
        String subject = request.getUserPrincipal() == null ? null : request.getUserPrincipal().getName();
        if (subject == null) throw new ClusterFailure(401, "UNAUTHORIZED", "集群请求必须认证");
        String path = request.getRequestURI(), method = request.getMethod();
        String analysisNode;
        try {
            analysisNode = org.ontograph.analysis.AnalysisRoutes.owner(path, request.getParameter("node"), properties.node());
        } catch (IllegalArgumentException error) {
            throw new ClusterFailure(400, "INVALID_ANALYSIS_OWNER", "分析节点名称不合法");
        }
        if (analysisNode != null) {
            if (!properties.peers().containsKey(analysisNode))
                throw new ClusterFailure(400, "INVALID_ANALYSIS_OWNER", "分析节点不在可信配置内");
            if (analysisNode.equals(properties.node())) {
                // 作业服务自行拒绝新提交；原作业状态/取消/结果在排空或元数据库故障时仍可访问。
                chain.doFilter(request, response);
            } else {
                if (hop != null) throw ClusterFailure.unknown();
                var node = new ClusterRepository.Node(analysisNode, identity.id(), "READY", true);
                forward(request, response, node, null, null, !method.equals("PUT"));
            }
            return;
        }
        var match = EXECUTION.matcher(path);
        boolean reservation = match.matches() && method.equals("PUT") && match.group(3) == null;
        boolean observation = match.matches() && (method.equals("GET") && !"cancel".equals(match.group(3)) || method.equals("POST") && "cancel".equals(match.group(3)));
        String graph = null, execution = id, binding = path;
        byte[] body = null;
        if (reservation || observation) {
            graph = match.group(1);
            execution = match.group(2);
        } else if (id != null) {
            var graphMatch = GRAPH.matcher(path);
            if (!method.equals("POST") || !graphMatch.matches())
                throw new ClusterFailure(400, "INVALID_EXECUTION_ID", "执行标识只能用于已预留的只读执行路径");
            graph = graphMatch.group(1);
            validatePath(graph, path);
        }
        if (graph != null) {
            if (request.getQueryString() != null)
                throw new ClusterFailure(400, "INVALID_EXECUTION_ID", "执行路由路径不能附带查询串");
            // 本地状态为已接受工作的直接证据，元数据库故障时仍可请求本实例停止。
            if ((hint == null || hint.equals(identity.id())) && executions.hasLocal(graph, execution, subject)
                    && (reservation || observation || executions.confirmed(graph, execution, subject))) {
                if (reservation) request.setAttribute(REGISTERED, Boolean.TRUE);
                response.setHeader(HttpExecutions.INSTANCE_HEADER, identity.id());
                chain.doFilter(request, response);
                return;
            }
            var repository = lifecycle.repository();
            ClusterRepository.Owner owner;
            if (reservation) {
                body = body(request, 4096);
                var value = json.readValue(body, ExecutionReserveRequest.class);
                if (value == null) throw new ClusterFailure(400, "INVALID_EXECUTION_REQUEST", "必须指定执行路径");
                validatePath(graph, value.path());
                binding = value.path();
                owner = repository.find(subject, graph, execution);
                if (owner == null) {
                    if (hint != null) target(hint, true);
                    String candidate = hint;
                    if (candidate == null && admission.accepting()) candidate = identity.id();
                    if (candidate == null) {
                        var available = repository.readyNodes().stream().filter(node -> properties.peers().containsKey(node.name())).toList();
                        if (available.isEmpty()) throw unavailable();
                        candidate = available.get(Math.floorMod(selection.getAndIncrement(), available.size())).instance();
                    }
                    owner = repository.claim(subject, graph, execution, binding, candidate, properties.recoveryMs());
                }
                if (!owner.path().equals(binding))
                    throw new ClusterFailure(409, "EXECUTION_CONFLICT", "执行标识已绑定其他路径");
            } else {
                owner = repository.find(subject, graph, execution);
                if (owner == null)
                    throw new ClusterFailure(404, "EXECUTION_NOT_FOUND", "执行归属未知或已过恢复期，请勿自动重放查询");
                if (!observation && !owner.path().equals(path))
                    throw new ClusterFailure(409, "EXECUTION_CONFLICT", "执行路径与预留不一致");
            }
            if (!owner.live()) throw ClusterFailure.unknown();
            if (hint != null && !hint.equals(owner.instance()))
                throw new ClusterFailure(409, "EXECUTION_INSTANCE_CHANGED", "请求代次与原执行归属不同，执行状态未知");
            var node = target(owner.instance(), false);
            if (owner.instance().equals(identity.id())) {
                if (reservation && owner.reserved() && !executions.hasLocal(graph, execution, subject))
                    throw new ClusterFailure(404, "EXECUTION_NOT_FOUND", "原本地预留已过期或不可确认，不能重新创建同一执行");
                if (!reservation && !observation) {
                    if (!owner.reserved())
                        throw new ClusterFailure(409, "EXECUTION_RESERVATION_PENDING", "原预留尚未完成，请按原标识完成预留，不能重放查询");
                    if (executions.hasLocal(graph, execution, subject)) executions.confirm(graph, execution, subject);
                }
                request.setAttribute(REGISTERED, Boolean.TRUE);
                response.setHeader(HttpExecutions.INSTANCE_HEADER, identity.id());
                chain.doFilter(body == null ? request : new Body(request, body), response);
                return;
            }
            if (hop != null) throw ClusterFailure.unknown();
            forward(request, response, node, owner.instance(), body, reservation || observation);
            return;
        }
        // 没有执行账本的旧REST续页仍可携带签发实例提示，但不能在排空实例上创建新工作。
        if (hint != null && method.equals("POST") && path.matches("/workbench/api/graphs/[a-z][a-z0-9-]{0,63}/exploration/neighbors")) {
            var node = target(hint, true);
            if (!hint.equals(identity.id())) {
                if (hop != null) throw ClusterFailure.unknown();
                forward(request, response, node, hint, null, false);
                return;
            }
        }
        if (!admission.accepting()) throw unavailable();
        chain.doFilter(request, response);
    }

    private ClusterRepository.Node target(String instance, boolean fresh) throws IOException {
        var node = lifecycle.repository().node(instance);
        if (node == null || !node.live() || node.state().equals("STOPPED") || !properties.peers().containsKey(node.name()))
            throw ClusterFailure.unknown();
        if (fresh && !node.state().equals("READY"))
            throw new ClusterFailure(409, "CURSOR_RESTART_REQUIRED", "签发实例已退出或排空，请从第一页重新展开");
        return node;
    }

    private void forward(HttpServletRequest request, HttpServletResponse response, ClusterRepository.Node node, String instance, byte[] supplied, boolean control) throws IOException {
        // 控制请求保留独立额度和连接，等待结果的数据请求不能占满停止/状态通道。
        var lane = control ? controlSlots : slots;
        if (!lane.tryAcquire())
            throw new ClusterFailure(503, "CLUSTER_PROXY_BUSY", "定向通道已满，请稍后读取原状态，勿自动重放执行");
        HttpUriRequestBase outgoing = null;
        ScheduledFuture<?> timeout = null;
        try {
            URI root = properties.peers().get(node.name());
            String base = root.toString().replaceFirst("/$", "");
            String query = instance == null && request.getQueryString() != null ? "?" + request.getQueryString() : "";
            outgoing = new HttpUriRequestBase(request.getMethod(), URI.create(base + request.getRequestURI() + query));
            for (String header : List.of("Authorization", "Content-Type", "Accept", HttpExecutions.HEADER)) {
                String value = single(request, header);
                if (value != null) outgoing.setHeader(header, value);
            }
            if (instance != null) outgoing.setHeader(HttpExecutions.INSTANCE_HEADER, instance);
            outgoing.setHeader(HOP, "1");
            if (!request.getMethod().equals("GET"))
                outgoing.setEntity(new ByteArrayEntity(supplied == null ? body(request, requestLimits.bytes()) : supplied, ContentType.APPLICATION_JSON));
            var target = outgoing;
            timeout = deadlines.schedule(() -> target.cancel(), properties.proxyTimeoutMs(), TimeUnit.MILLISECONDS);
            try (var upstream = client.executeOpen(null, outgoing, null)) {
                if (upstream.getCode() >= 300 && upstream.getCode() < 400)
                    throw new ClusterFailure(502, "CLUSTER_BAD_RESPONSE", "原实例返回不支持的重定向，执行状态未知");
                byte[] value;
                if (upstream.getEntity() == null) value = new byte[0];
                else try (var input = upstream.getEntity().getContent()) {
                    value = input.readNBytes(16 * 1024 * 1024 + 1);
                    if (value.length > 16 * 1024 * 1024)
                        throw new ClusterFailure(502, "CLUSTER_BAD_RESPONSE", "原实例响应超过路由上限，执行状态未知");
                }
                response.setStatus(upstream.getCode());
                if (instance != null) response.setHeader(HttpExecutions.INSTANCE_HEADER, instance);
                response.setHeader("Cache-Control", "no-store");
                for (String header : List.of("Content-Type", "WWW-Authenticate")) {
                    var selected = upstream.getFirstHeader(header);
                    if (selected != null) response.setHeader(header, selected.getValue());
                }
                response.getOutputStream().write(value);
            }
        } catch (IOException failure) {
            throw ClusterFailure.unknown();
        } finally {
            if (timeout != null) timeout.cancel(false);
            if (outgoing != null) outgoing.cancel();
            lane.release();
        }
    }

    private static ClusterFailure unavailable() {
        return new ClusterFailure(503, "CLUSTER_NOT_ACCEPTING", "实例正在排空或暂不可接收新工作，请使用健康入口");
    }

    private static void validateId(String value) {
        try {
            SchemaPublication.validateId(value);
        } catch (IllegalArgumentException error) {
            throw new ClusterFailure(400, "INVALID_EXECUTION_ID", "实例或执行标识不合法");
        }
    }

    private static void validatePath(String graph, String path) {
        try {
            HttpExecutions.validatePath(graph, path);
        } catch (IllegalArgumentException error) {
            throw new ClusterFailure(400, "INVALID_EXECUTION_REQUEST", error.getMessage());
        }
    }

    private static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements() || value.length() > 4096)
            throw new ClusterFailure(400, "INVALID_EXECUTION_ID", "请求头只能出现一次且须符合长度限制");
        return value;
    }

    private static byte[] body(HttpServletRequest request, int limit) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(limit + 1);
        if (bytes.length > limit) throw new ClusterFailure(413, "BODY_TOO_LARGE", "请求正文超过路由上限：限制=" + limit + "字节");
        return bytes;
    }

    private void error(HttpServletResponse response, int status, String code, String message) throws IOException {
        if (response.isCommitted()) return;
        response.resetBuffer();
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), Map.of("code", code, "message", message));
    }

    private static final class Body extends HttpServletRequestWrapper {
        final byte[] bytes;

        Body(HttpServletRequest request, byte[] bytes) {
            super(request);
            this.bytes = bytes;
        }

        @Override
        public ServletInputStream getInputStream() {
            var input = new ByteArrayInputStream(bytes);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return input.read(target, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new IllegalStateException("执行路由使用同步有界正文");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }

    @PreDestroy
    public void close() throws IOException {
        deadlines.shutdownNow();
        client.close();
    }
}
