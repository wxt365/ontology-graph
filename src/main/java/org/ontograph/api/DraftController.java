package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.vo.request.DraftPreviewRequest;
import org.ontograph.api.vo.request.DraftQualityRequest;
import org.ontograph.api.vo.request.DraftRevisionRequest;
import org.ontograph.api.vo.request.DraftSaveRequest;
import org.ontograph.workbench.WorkbenchDocuments;
import org.ontograph.workbench.WorkbenchService;

/** 草稿保存、冻结检查与预览，检查操作不发布模型。 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class DraftController {
    private final WorkbenchService workbench;
    private final WorkbenchRequests requests;

    DraftController(WorkbenchService workbench, WorkbenchRequests requests) {
        this.workbench = workbench;
        this.requests = requests;
    }

    /**
     * 读取可未完成的建模草稿及独立 revision，不访问 Doris；不存在返回 404。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft")
    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(@PathVariable String graph) throws IOException {
        var value = workbench.draft(graph);
        if (value == null)
            throw new GraphController.Failure(404, "DRAFT_NOT_FOUND", "尚未保存建模草稿");
        return value;
    }

    /**
     * 严格JSON，请求体受graph.http.request.max-body-bytes约束（默认1 MiB）；首次 expectedRevision=0，冲突返回 409，不改变已发布映射。
     */
    @PutMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft", consumes = {"application/json",
            "application/*+json"})
    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> saveDraft(@PathVariable String graph,
                                                                    HttpServletRequest request) throws IOException {
        var body = requests.read(request, DraftSaveRequest.class);
        try {
            return workbench.draft(graph, body.expectedRevision(), body.content());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 校验冻结草稿的完整性、Doris 表列/键类型与属性期望类型；不发布，也不隐式扫描业务数据。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/validate", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftValidation validateDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, DraftRevisionRequest.class);
        try {
            return workbench.validateDraft(graph, body.draftRevision());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 回读当前指定草稿修订已保存的检查报告；不查询 Doris，不生成新的模型或检查结论。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/review")
    WorkbenchService.DraftReviews draftReviews(@PathVariable String graph,
                                               @RequestParam(required = false) String draftRevision) throws IOException {
        try {
            if (draftRevision == null || !draftRevision.matches("[0-9]{1,19}") || Long.parseLong(draftRevision) < 1)
                throw new IllegalArgumentException("draftRevision 必须为正整数");
            return workbench.draftReviews(graph, Long.parseLong(draftRevision));
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 按不可变模型读取历史检查记录，供新草稿或发布历史对照；不冒充当前数据检查结论。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/models/{id}/review")
    WorkbenchService.DraftReviews modelReviews(@PathVariable String graph, @PathVariable String id) throws IOException {
        try {
            var value = workbench.modelReviews(graph, id);
            if (value == null)
                throw new GraphController.Failure(404, "MODEL_REVISION_NOT_FOUND", "模型修订不存在");
            return value;
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 对选定点/边及其依赖读取 1～100 条样例；返回草稿专属身份和截断状态，不切换已发布映射。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/preview", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftPreview previewDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, DraftPreviewRequest.class);
        try {
            return workbench.previewDraft(graph, body.draftRevision(), body.target(), body.label(),
                    body.limit() == null ? 20 : body.limit());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 显式对冻结草稿执行质量检查；报告绑定 draftRevision/modelRevision，保留原质量预算及不完整语义。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/quality", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftQuality qualityDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, DraftQualityRequest.class);
        try {
            return workbench.qualityDraft(graph, body.draftRevision(), body.qualityOptions());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }
}
