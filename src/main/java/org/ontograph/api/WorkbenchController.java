package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.DashboardSaveRequest;
import org.ontograph.api.vo.request.DraftPreviewRequest;
import org.ontograph.api.vo.request.DraftQualityRequest;
import org.ontograph.api.vo.request.DraftRevisionRequest;
import org.ontograph.api.vo.request.DraftSaveRequest;
import org.ontograph.api.vo.request.PublicationPrepareRequest;
import org.ontograph.api.vo.request.PublicationRequest;
import org.ontograph.api.vo.request.QueryAssetRunRequest;
import org.ontograph.api.vo.request.QueryAssetSaveRequest;
import org.ontograph.metadata.DorisCatalog;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;
import org.ontograph.workbench.ModelComparison;
import org.ontograph.workbench.PublicationReview;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchDocuments;
import org.ontograph.workbench.WorkbenchService;

/**
 * 同域工作台 API；除无敏感信息的 bootstrap 外，全部沿用业务 HTTP 认证。
 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class WorkbenchController {
    private final WorkbenchService workbench;
    private final GraphService graphs;
    private final HttpAuthProperties authentication;
    private final ObjectMapper json;
    private final Validator validator;
    private final HttpExecutions executions;
    private final HttpRequestLimits requestLimits;

    WorkbenchController(WorkbenchService workbench, GraphService graphs, HttpAuthProperties authentication,
                        ObjectMapper json, Validator validator, HttpExecutions executions) {
        this(workbench, graphs, authentication, json, validator, executions, HttpRequestLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    WorkbenchController(WorkbenchService workbench, GraphService graphs, HttpAuthProperties authentication,
                        ObjectMapper json, Validator validator, HttpExecutions executions, HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.workbench = workbench;
        this.graphs = graphs;
        this.authentication = authentication;
        this.json = QueryAssets.mapper(json)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        this.validator = validator;
        this.executions = executions;
    }

    /**
     * 登录页初始化只返回是否需要认证，不返回账号、图名或连接信息。
     */
    @GetMapping("/bootstrap")
    Map<String, Boolean> bootstrap() {
        return Map.of("requiresAuthentication", authentication.authenticationEnabled());
    }

    /**
     * 当前图的保存查询，按UUID排他游标分页；不执行查询、不返回参数默认值和语句正文。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries")
    QueryAssets.Page queries(@PathVariable String graph, @RequestParam(required = false) String after,
                             @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.queries(graph, after, limit(limit));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 条件保存完整查询及参数定义，新建expectedRevision=0，每次成功生成不可变递增修订。
     */
    @PutMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}", consumes = {"application/json",
            "application/*+json"})
    QueryAssets.Revision saveQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, QueryAssetSaveRequest.class);
        try {
            return workbench.saveQuery(graph, id, body.expectedRevision(), body.mappingVersion(), body.content());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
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
            throw invalid(error);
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
            var history = workbench.queryHistory(graph, id, positive(beforeRevision), limit(limit));
            if (history == null)
                throw new GraphController.Failure(404, "QUERY_ASSET_NOT_FOUND", "查询资产不存在");
            return history;
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 重新编译并检查所引用Doris元数据，返回旧/新绑定及修复或确认状态，不执行数据查询。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}/inspect", consumes = {"application/json",
            "application/*+json"})
    QueryAssets.Inspection inspectQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, QueryAssetRunRequest.class);
        try {
            return workbench.inspectQuery(graph, id, body.revision(), body.mappingVersion(), body.parameters());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 执行指定查询修订；重新检查映射，口径改变须带用户本次确认的摘要，否则409。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/queries/{id}/execute", consumes = {"application/json",
            "application/*+json"})
    GraphService.Result executeQuery(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, QueryAssetRunRequest.class);
        try {
            if (request.getHeader(HttpExecutions.HEADER) == null)
                return workbench.executeQuery(graph, id, body.revision(), body.mappingVersion(), body.parameters(),
                        body.acceptedBinding());
            return ExecutionRequests.run(executions, graph, request, cancellation -> workbench.executeQuery(graph, id,
                    body.revision(), body.mappingVersion(), body.parameters(), body.acceptedBinding(), cancellation));
        } catch (QueryAssets.ReviewRequired error) {
            throw new GraphController.Failure(409, "QUERY_ASSET_REVIEW_REQUIRED", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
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

    /**
     * 合并已发布图、草稿及看板；after 为排他文件名游标，默认 20 项，最多 100 项。
     */
    @GetMapping("/graphs")
    WorkbenchService.Page graphs(@RequestParam(required = false) String after,
                                 @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.graphs(after, limit(limit));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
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
        var body = read(request, DraftSaveRequest.class);
        try {
            return workbench.draft(graph, body.expectedRevision(), body.content());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 校验冻结草稿的完整性、Doris 表列/键类型与属性期望类型；不发布，也不隐式扫描业务数据。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/validate", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftValidation validateDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, DraftRevisionRequest.class);
        try {
            return workbench.validateDraft(graph, body.draftRevision());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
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
            throw invalid(error);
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
            throw invalid(error);
        }
    }

    /**
     * 对选定点/边及其依赖读取 1～100 条样例；返回草稿专属身份和截断状态，不切换已发布映射。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/preview", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftPreview previewDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, DraftPreviewRequest.class);
        try {
            return workbench.previewDraft(graph, body.draftRevision(), body.target(), body.label(),
                    body.limit() == null ? 20 : body.limit());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 显式对冻结草稿执行质量检查；报告绑定 draftRevision/modelRevision，保留原质量预算及不完整语义。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/draft/quality", consumes = {"application/json",
            "application/*+json"})
    WorkbenchService.DraftQuality qualityDraft(@PathVariable String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, DraftQualityRequest.class);
        try {
            return workbench.qualityDraft(graph, body.draftRevision(), body.qualityOptions());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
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
        var body = read(request, DashboardSaveRequest.class);
        try {
            return workbench.dashboard(graph, body.expectedRevision(), body.content());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 首次提交前按 draftRevision 冻结完整模型并保留 UUID；同一 UUID 更换草稿修订返回 409。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}/prepare", consumes = {
            "application/json", "application/*+json"})
    WorkbenchDocuments.PublicationIntent prepare(@PathVariable String graph, @PathVariable String id,
                                                 HttpServletRequest request) throws IOException {
        var body = read(request, PublicationPrepareRequest.class);
        try {
            return workbench.prepare(graph, id, body.draftRevision());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 按冻结模型执行 Doris 校验和条件发布；已成功的同标识重试始终返回原版本，不重复发布。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}", consumes = {"application/json",
            "application/*+json"})
    SchemaPublication.Result publish(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, PublicationRequest.class);
        try {
            return workbench.publish(graph, id, body.modelRevision(), body.reviewDigest(),
                    Boolean.TRUE.equals(body.acknowledgeImpact()));
        } catch (QueryAssets.ReviewRequired error) {
            throw new GraphController.Failure(409, "PUBLICATION_REVIEW_REQUIRED", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 检查原冻结修订，列出差异、全部保存查询修订及相关看板影响，不运行数据查询。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}/review", consumes = {
            "application/json", "application/*+json"})
    PublicationReview.Result reviewPublication(@PathVariable String graph, @PathVariable String id,
                                               HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, PublicationRequest.class);
        try {
            return workbench.reviewPublication(graph, id, body.modelRevision());
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 回读已生成报告并校验摘要；回读不重新扫描资产或Doris。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}/reviews/{digest}")
    PublicationReview.Result publicationReview(@PathVariable String graph, @PathVariable String id,
                                               @PathVariable String digest) throws IOException {
        try {
            var result = workbench.publicationReview(graph, id, digest);
            if (result == null)
                throw new GraphController.Failure(404, "PUBLICATION_REVIEW_NOT_FOUND", "发布影响报告不存在");
            return result;
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 读取提交证据；PREPARED 仅表示已保留意向，不表示后台仍执行，也不代表已发布。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}")
    SchemaPublication.Result publication(@PathVariable String graph, @PathVariable String id) throws IOException {
        try {
            var result = workbench.publication(graph, id);
            if (result == null)
                throw new GraphController.Failure(404, "PUBLICATION_NOT_FOUND", "发布意向不存在");
            return result;
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 按 UUID 字典序分页读取可恢复的发布记录；默认 20，最多 100，after 为排他游标。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications")
    WorkbenchService.Publications publications(@PathVariable String graph, @RequestParam(required = false) String after,
                                               @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.publications(graph, after, limit(limit));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 读取不可变完整模型，并核验内容摘要；损坏或丢失不替换为最新草稿。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/models/{id}")
    WorkbenchDocuments.ModelRevision model(@PathVariable String graph, @PathVariable String id) throws IOException {
        try {
            var value = workbench.model(graph, id);
            if (value == null)
                throw new GraphController.Failure(404, "MODEL_REVISION_NOT_FOUND", "模型修订不存在");
            return value;
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 比较两个已提交版本的映射、说明和逻辑UUID；只读本地历史，不校验当前Doris或改变草稿。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/versions/comparison")
    ModelComparison.Result compareVersions(@PathVariable String graph, @RequestParam String fromVersion,
                                           @RequestParam String toVersion) throws IOException {
        try {
            if (!fromVersion.matches("[0-9]{1,19}") || !toVersion.matches("[0-9]{1,19}"))
                throw new IllegalArgumentException("fromVersion和toVersion必须为正整数");
            return workbench.compareVersions(graph, Long.parseLong(fromVersion), Long.parseLong(toVersion));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 读取历史映射及对应的显示说明/布局；旧 API 发布版本返回无历史说明的基础模型。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/versions/{version}/model")
    WorkbenchService.VersionModel versionModel(@PathVariable String graph, @PathVariable String version)
            throws IOException {
        try {
            if (!version.matches("[0-9]{1,19}"))
                throw new IllegalArgumentException("version 必须为正整数");
            return workbench.versionModel(graph, Long.parseLong(version));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 当前选库内按字面表名前缀查找，默认返回 20 项，最多 100 项；与图查询共享额度。
     */
    @GetMapping("/catalog/tables")
    List<DorisCatalog.Table> tables(@RequestParam(defaultValue = "") String search,
                                    @RequestParam(defaultValue = "20") String limit) throws SQLException {
        try {
            return graphs.catalogTables(search, limit(limit));
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    /**
     * 读取指定表或视图最多 1024 列，按列顺序返回；表不存在返回空数组。
     */
    @GetMapping("/catalog/tables/{table}/columns")
    List<DorisCatalog.Column> columns(@PathVariable String table) throws SQLException {
        try {
            return graphs.catalogColumns(table);
        } catch (IllegalArgumentException error) {
            throw invalid(error);
        }
    }

    private static int limit(String value) {
        if (!value.matches("[0-9]{1,3}"))
            throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        int limit = Integer.parseInt(value);
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        return limit;
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] bytes = requestLimits.read(request);
        T body = json.readValue(bytes, type);
        if (body == null || !validator.validate(body).isEmpty())
            throw new GraphController.Failure(400, "INVALID_WORKBENCH_DOCUMENT", "请求字段缺失或取值不合法");
        return body;
    }

    private static GraphController.Failure invalid(IllegalArgumentException error) {
        return new GraphController.Failure(400, "INVALID_WORKBENCH_DOCUMENT", error.getMessage());
    }
}
