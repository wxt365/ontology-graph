package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.QueryAssetRunRequest;
import org.ontograph.api.vo.request.QueryAssetSaveRequest;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchService;

/** 保存查询的版本管理、检查和执行，运行时沿用原请求取消上下文。 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class QueryAssetController {
    private final WorkbenchService workbench;
    private final WorkbenchRequests requests;
    private final HttpExecutions executions;

    QueryAssetController(WorkbenchService workbench, WorkbenchRequests requests, HttpExecutions executions) {
        this.workbench = workbench;
        this.requests = requests;
        this.executions = executions;
    }

    /**
     * 当前图的保存查询，按UUID排他游标分页；不执行查询、不返回参数默认值和语句正文。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries")
    QueryAssets.Page queries(@PathVariable String graph, @RequestParam(required = false) String after,
                             @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.queries(graph, after, WorkbenchRequests.limit(limit));
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 条件保存完整查询及参数定义，新建expectedRevision=0，每次成功生成不可变递增修订。
     */
    @PutMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}", consumes = {"application/json",
            "application/*+json"})
    QueryAssets.Revision saveQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, QueryAssetSaveRequest.class);
        try {
            return workbench.saveQuery(graph, id, body.expectedRevision(), body.mappingVersion(), body.content());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * revision省略读取最新，指定修订只能读取已提交历史；损坏文件不回退到最新内容。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}")
    QueryAssets.Revision queryAsset(@PathVariable String graph, @PathVariable String id,
                                    @RequestParam(required = false) String revision) throws IOException {
        try {
            var asset = workbench.queryAsset(graph, id, positive(revision));
            if (asset == null)
                throw new GraphController.Failure(404, "QUERY_ASSET_NOT_FOUND", "查询资产或修订不存在");
            return asset;
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 从最新修订倒序读取摘要，beforeRevision为排他游标；不公开未提交未来历史。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}/history")
    QueryAssets.History queryHistory(@PathVariable String graph, @PathVariable String id,
                                     @RequestParam(required = false) String beforeRevision, @RequestParam(defaultValue = "20") String limit)
            throws IOException {
        try {
            var history = workbench.queryHistory(graph, id, positive(beforeRevision), WorkbenchRequests.limit(limit));
            if (history == null)
                throw new GraphController.Failure(404, "QUERY_ASSET_NOT_FOUND", "查询资产不存在");
            return history;
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 重新编译并检查所引用Doris元数据，返回旧/新绑定及修复或确认状态，不执行数据查询。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}/inspect", consumes = {"application/json",
            "application/*+json"})
    QueryAssets.Inspection inspectQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, QueryAssetRunRequest.class);
        try {
            return workbench.inspectQuery(graph, id, body.revision(), body.mappingVersion(), body.parameters());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 执行指定查询修订；重新检查映射，口径改变须带用户本次确认的摘要，否则409。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}/execute", consumes = {"application/json",
            "application/*+json"})
    GraphService.Result executeQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, QueryAssetRunRequest.class);
        try {
            if (request.getHeader(HttpExecutions.HEADER) == null)
                return workbench.executeQuery(graph, id, body.revision(), body.mappingVersion(), body.parameters(),
                        body.acceptedBinding());
            return ExecutionRequests.run(executions, graph, request, cancellation -> workbench.executeQuery(graph, id,
                    body.revision(), body.mappingVersion(), body.parameters(), body.acceptedBinding(), cancellation));
        } catch (QueryAssets.ReviewRequired error) {
            throw new GraphController.Failure(409, "QUERY_ASSET_REVIEW_REQUIRED", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    private static Long positive(String value) {
        if (value == null)
            return null;
        if (!value.matches("[0-9]{1,19}"))
            throw new IllegalArgumentException("revision必须为正整数");
        long parsed = Long.parseLong(value);
        if (parsed < 1)
            throw new IllegalArgumentException("revision必须为正整数");
        return parsed;
    }
}
