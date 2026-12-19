package org.ontograph.cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.ontograph.api.execution.HttpExecutions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 认证后阻止非集群实例的新业务；故障时不切断本地已接受执行的观察与取消。
 */
@Component
@ConditionalOnProperty(name = "graph.cluster.enabled", havingValue = "false", matchIfMissing = true)
public final class StandaloneReaderFilter extends OncePerRequestFilter {
    private static final String UUID = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Pattern EXECUTION = Pattern.compile(
            "/workbench/api/graphs/([a-z][a-z0-9-]{0,63})/executions/(" + UUID + ")(?:/(summary|cancel))?");
    private static final Pattern GRAPH = Pattern.compile("/(?:graphs|workbench/api/graphs)/([a-z][a-z0-9-]{0,63})(?:/.*)?");
    private final StandaloneReaderLifecycle lifecycle;
    private final WorkAdmission admission;
    private final HttpExecutions executions;
    private final ObjectMapper json;

    public StandaloneReaderFilter(StandaloneReaderLifecycle lifecycle, WorkAdmission admission,
                                  HttpExecutions executions, ObjectMapper json) {
        this.lifecycle = lifecycle;
        this.admission = admission;
        this.executions = executions;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !lifecycle.enabled() || !(path.startsWith("/graphs/") || path.startsWith("/workbench/api/"))
                || request.getMethod().equals("GET") && path.equals("/workbench/api/bootstrap");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (admission.accepting() || accepted(request)) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(503);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), Map.of("code", "METADATA_READER_NOT_READY",
                "message", "元数据读取要求尚未确认，实例暂不接收新工作"));
    }

    private boolean accepted(HttpServletRequest request) {
        String path = request.getRequestURI(), method = request.getMethod();
        // 新提交仍由作业服务检查准入；原任务控制不依赖元数据库或在线查询额度。
        if (org.ontograph.analysis.AnalysisRoutes.matches(path)) return true;
        String owner = request.getUserPrincipal() == null ? "anonymous-loopback" : request.getUserPrincipal().getName();
        var match = EXECUTION.matcher(path);
        if (match.matches()) {
            // 观察和取消仍由原控制器核对主体、实例及标识；未知执行保留原404语义。
            if (method.equals("GET") && !"cancel".equals(match.group(3))
                    || method.equals("POST") && "cancel".equals(match.group(3))) return true;
            return method.equals("PUT") && match.group(3) == null
                    && executions.hasLocal(match.group(1), match.group(2), owner);
        }
        if (!method.equals("POST")) return false;
        var graph = GRAPH.matcher(path);
        var headers = request.getHeaders(HttpExecutions.HEADER);
        String id = headers.hasMoreElements() ? headers.nextElement() : null;
        if (id == null || headers.hasMoreElements() || !id.matches(UUID) || !graph.matches()) return false;
        String name = graph.group(1);
        // 客户端头本身不是已接受工作的证据：必须绑定本地主体、图和只读路径。
        if (!executions.hasLocal(name, id, owner) || !executions.confirmed(name, id, owner)) return false;
        try {
            return executions.status(name, id, owner).path().equals(path);
        } catch (HttpExecutions.Failure error) {
            return false;
        }
    }
}
