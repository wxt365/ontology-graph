package org.ontograph.api;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.vo.request.DashboardSaveRequest;
import org.ontograph.workbench.WorkbenchDocuments;
import org.ontograph.workbench.WorkbenchService;

/** 兼容单看板地址，仍读写默认看板。 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class DefaultDashboardController {
    private final WorkbenchService workbench;
    private final WorkbenchRequests requests;

    DefaultDashboardController(WorkbenchService workbench, WorkbenchRequests requests) {
        this.workbench = workbench;
        this.requests = requests;
    }

    /**
     * 读取看板标题、查询卡片和布局；不存在返回 404，不执行卡片查询。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/dashboard")
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(@PathVariable String graph) throws IOException {
        var value = workbench.dashboard(graph);
        if (value == null)
            throw new GraphController.Failure(404, "DASHBOARD_NOT_FOUND", "尚未保存看板");
        return value;
    }

    /**
     * 保存最多 24 张卡片及布局；参数保留 JSON 原文，revision 冲突返回 409。
     */
    @PutMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/dashboard", consumes = {"application/json",
            "application/*+json"})
    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> saveDashboard(@PathVariable String graph,
                                                                            HttpServletRequest request) throws IOException {
        var body = requests.read(request, DashboardSaveRequest.class);
        try {
            return workbench.dashboard(graph, body.expectedRevision(), body.content());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }
}
