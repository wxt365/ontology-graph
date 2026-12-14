package org.ontograph.api;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.ExecutionReserveRequest;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.cluster.ClusterRoutingFilter;
import org.ontograph.cluster.ClusterLifecycle;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 状态与取消端点不包含语句/参数/业务结果，认证边界与现有查询相同。
 */
@RestController
@RequestMapping(path = "/workbench/api/graphs/{graph:[a-z][a-z0-9-]{0,63}}/executions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
class ExecutionController {
    private final HttpExecutions executions;
    private final ObjectMapper json;
    private final Validator validator;
    private final ClusterLifecycle cluster;

    ExecutionController(HttpExecutions executions, ObjectMapper json, Validator validator) {
        this(executions, json, validator, null);
    }

    @Autowired
    ExecutionController(HttpExecutions executions, ObjectMapper json, Validator validator, ClusterLifecycle cluster) {
        this.executions = executions;
        this.json = QueryAssets.mapper(json);
        this.validator = validator;
        this.cluster = cluster;
    }

    /**
     * 同一标识同一路径的预留可重读；不启动查询，账本满时503，不驱逐正在执行的请求。
     */
    @PutMapping(consumes = {"application/json", "application/*+json"})
    HttpExecutions.Status reserve(@PathVariable String graph, @PathVariable String id, HttpServletRequest request) throws IOException {
        var bytes = request.getInputStream().readNBytes(4097);
        if (bytes.length > 4096) throw new GraphController.Failure(413, "BODY_TOO_LARGE", "执行预留请求超过4 KiB");
        var body = json.readValue(bytes, ExecutionReserveRequest.class);
        if (body == null || !validator.validate(body).isEmpty())
            throw new GraphController.Failure(400, "INVALID_EXECUTION_REQUEST", "必须指定只读执行路径");
        try {
            String owner = ExecutionRequests.owner(request);
            boolean registered = Boolean.TRUE.equals(request.getAttribute(ClusterRoutingFilter.REGISTERED));
            var status = executions.reserveRegistered(graph, id, owner, body.path(), registered);
            if (registered) {
                cluster.repository().confirm(owner, graph, id, executions.instanceId());
                executions.confirm(graph, id, owner);
            }
            return status;
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXECUTION_REQUEST", error.getMessage());
        }
    }

    /**
     * 查看本实例状态；404仅表示未知/过期，不能据此宣称查询已取消。
     */
    @GetMapping
    HttpExecutions.Status status(@PathVariable String graph, @PathVariable String id, HttpServletRequest request) {
        ExecutionRequests.instance(executions, request);
        try {
            return executions.status(graph, id, ExecutionRequests.owner(request));
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXECUTION_REQUEST", error.getMessage());
        }
    }

    /**
     * 只读本次执行摘要，与账本同保留期；预留无摘要，选计划前失败保留未选定及已发生工作。
     */
    @GetMapping("/summary")
    HttpExecutions.Summary summary(@PathVariable String graph, @PathVariable String id, HttpServletRequest request) {
        ExecutionRequests.instance(executions, request);
        try {
            return executions.summary(graph, id, ExecutionRequests.owner(request));
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXECUTION_REQUEST", error.getMessage());
        }
    }

    /**
     * 置位取消并返回观察状态；CANCEL_REQUESTED不表示Doris已停止，重复取消不会再次执行查询。
     */
    @PostMapping("/cancel")
    HttpExecutions.Status cancel(@PathVariable String graph, @PathVariable String id, HttpServletRequest request) {
        ExecutionRequests.instance(executions, request);
        try {
            return executions.cancel(graph, id, ExecutionRequests.owner(request));
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXECUTION_REQUEST", error.getMessage());
        }
    }
}
