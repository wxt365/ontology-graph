package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.*;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.DashboardBindings;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchDocuments;
import org.ontograph.workbench.WorkbenchService;

/**
 * 多看板与绑定卡片接口；旧/dashboard接口继续映射default，不迁移或复制旧文件。
 */
@RestController
@RequestMapping(path = "/workbench/api/graphs/{graph:[a-z][a-z0-9-]{0,63}}/dashboards", produces = MediaType.APPLICATION_JSON_VALUE)
class DashboardController {
    private final WorkbenchService service;
    private final ObjectMapper json;
    private final Validator validator;
    private final HttpExecutions executions;
    private final HttpRequestLimits requestLimits;

    DashboardController(WorkbenchService service, ObjectMapper json, Validator validator, HttpExecutions executions) {
        this(service, json, validator, executions, HttpRequestLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    DashboardController(WorkbenchService service, ObjectMapper json, Validator validator, HttpExecutions executions, HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.service = service;
        this.json = QueryAssets.mapper(json);
        this.validator = validator;
        this.executions = executions;
    }

    /**
     * 看板标识排他分页；default是旧单看板或尚未保存的默认入口，不执行任何卡片查询。
     */
    @GetMapping
    DashboardBindings.Boards boards(@PathVariable String graph, @RequestParam(required = false) String after, @RequestParam(defaultValue = "20") String limit) throws IOException {
        if (!limit.matches("[0-9]{1,3}")) throw new IllegalArgumentException("limit必须为1到100");
        return service.boards(graph, after, Integer.parseInt(limit));
    }

    /**
     * 返回独立revision与完整布局，不存在返回404。
     */
    @GetMapping("/{board}")
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(@PathVariable String graph, @PathVariable String board) throws IOException {
        var result = service.board(graph, board);
        if (result == null) throw new GraphController.Failure(404, "DASHBOARD_NOT_FOUND", "看板尚未保存");
        return result;
    }

    /**
     * 条件保存看板及卡片；绑定查询须引用已提交修订，不能通过通用PUT伪造口径确认。
     */
    @PutMapping(path = "/{board}", consumes = {"application/json", "application/*+json"})
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> save(@PathVariable String graph, @PathVariable String board, HttpServletRequest request) throws IOException {
        var body = read(request, DashboardSaveRequest.class);
        return service.board(graph, board, body.expectedRevision(), body.content());
    }

    /**
     * 检查已保存卡片的固定修订、最新修订提示及映射状态，参数只对本次检查有效。
     */
    @PostMapping(path = "/{board}/cards/{card}/inspect", consumes = {"application/json", "application/*+json"})
    DashboardBindings.Inspection inspect(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardRunRequest.class);
        return service.inspectCard(graph, board, card, body.parameters(), body.expectedRevision());
    }

    /**
     * 使用保存的修订及当前映射执行；本次参数优先，未确认口径不能绕过服务端执行门槛。
     */
    @PostMapping(path = "/{board}/cards/{card}/execute", consumes = {"application/json", "application/*+json"})
    GraphService.Result execute(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardRunRequest.class);
        if (body.expectedRevision() == null) throw new IllegalArgumentException("执行必须指定看板expectedRevision");
        if (request.getHeader(HttpExecutions.HEADER) == null)
            return service.executeCard(graph, board, card, body.expectedRevision(), body.parameters());
        return ExecutionRequests.run(executions, graph, request, cancellation -> service.executeCard(graph, board, card, body.expectedRevision(), body.parameters(), cancellation));
    }

    /**
     * 作者核对当前口径后按revision保存确认，不运行查询，也不影响其他卡片。
     */
    @PostMapping(path = "/{board}/cards/{card}/confirm", consumes = {"application/json", "application/*+json"})
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> confirm(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardConfirmationRequest.class);
        return service.confirmCard(graph, board, card, body.expectedRevision(), body.mappingVersion(), body.bindingDigest(), body.parameters());
    }

    /**
     * 候选修订对照与参数/映射检查，不修改已绑定修订，不执行数据查询。
     */
    @PostMapping(path = "/{board}/cards/{card}/upgrade/preview", consumes = {"application/json", "application/*+json"})
    DashboardBindings.Upgrade preview(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardUpgradeRequest.class);
        return service.previewUpgrade(graph, board, card, body.expectedRevision(), body.revision(), body.parameters());
    }

    /**
     * 仅试跑候选修订，结果标注实际映射；口径变化需明确提供当前检查摘要。
     */
    @PostMapping(path = "/{board}/cards/{card}/upgrade/trial", consumes = {"application/json", "application/*+json"})
    GraphService.Result trial(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardUpgradeRequest.class);
        if (body.mappingVersion() == null) throw new IllegalArgumentException("试跑必须指定mappingVersion");
        if (request.getHeader(HttpExecutions.HEADER) == null)
            return service.trialUpgrade(graph, board, card, body.expectedRevision(), body.revision(), body.mappingVersion(), body.parameters(), body.bindingDigest());
        return ExecutionRequests.run(executions, graph, request, cancellation -> service.trialUpgrade(graph, board, card, body.expectedRevision(), body.revision(), body.mappingVersion(), body.parameters(), body.bindingDigest(), cancellation));
    }

    /**
     * 显式采用候选并条件保存新看板revision；绑定、参数和该卡片的口径确认共同切换。
     */
    @PostMapping(path = "/{board}/cards/{card}/upgrade", consumes = {"application/json", "application/*+json"})
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> adopt(@PathVariable String graph, @PathVariable String board, @PathVariable String card, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, CardUpgradeRequest.class);
        if (body.mappingVersion() == null || body.bindingDigest() == null)
            throw new IllegalArgumentException("采用修订必须指定版本和检查摘要");
        return service.adoptUpgrade(graph, board, card, body.expectedRevision(), body.revision(), body.mappingVersion(), body.parameters(), body.bindingDigest());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<GraphErrors.ErrorBody> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(new GraphErrors.ErrorBody("INVALID_WORKBENCH_DOCUMENT", error.getMessage()));
    }

    @ExceptionHandler(QueryAssets.ReviewRequired.class)
    ResponseEntity<GraphErrors.ErrorBody> review(QueryAssets.ReviewRequired error) {
        return ResponseEntity.status(409).body(new GraphErrors.ErrorBody("QUERY_ASSET_REVIEW_REQUIRED", error.getMessage()));
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] bytes = requestLimits.read(request);
        T value = json.readValue(bytes, type);
        if (value == null || !validator.validate(value).isEmpty())
            throw new IllegalArgumentException("请求字段缺失或取值不合法");
        return value;
    }
}
