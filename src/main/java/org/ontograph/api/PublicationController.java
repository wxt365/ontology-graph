package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.vo.request.PublicationPrepareRequest;
import org.ontograph.api.vo.request.PublicationRequest;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.workbench.ModelComparison;
import org.ontograph.workbench.PublicationReview;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchDocuments;
import org.ontograph.workbench.WorkbenchService;

/** 模型冻结、影响审查、条件发布和历史版本回读。 */
@RestController
@RequestMapping(path = "/workbench/api", produces = MediaType.APPLICATION_JSON_VALUE)
class PublicationController {
    private final WorkbenchService workbench;
    private final WorkbenchRequests requests;

    PublicationController(WorkbenchService workbench, WorkbenchRequests requests) {
        this.workbench = workbench;
        this.requests = requests;
    }

    /**
     * 首次提交前按 draftRevision 冻结完整模型并保留 UUID；同一 UUID 更换草稿修订返回 409。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}/prepare", consumes = {
            "application/json", "application/*+json"})
    WorkbenchDocuments.PublicationIntent prepare(@PathVariable String graph, @PathVariable String id,
                                                 HttpServletRequest request) throws IOException {
        var body = requests.read(request, PublicationPrepareRequest.class);
        try {
            return workbench.prepare(graph, id, body.draftRevision());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 按冻结模型执行 Doris 校验和条件发布；已成功的同标识重试始终返回原版本，不重复发布。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}", consumes = {"application/json",
            "application/*+json"})
    SchemaPublication.Result publish(@PathVariable String graph, @PathVariable String id, HttpServletRequest request)
            throws IOException, SQLException {
        var body = requests.read(request, PublicationRequest.class);
        try {
            return workbench.publish(graph, id, body.modelRevision(), body.reviewDigest(),
                    Boolean.TRUE.equals(body.acknowledgeImpact()));
        } catch (QueryAssets.ReviewRequired error) {
            throw new GraphController.Failure(409, "PUBLICATION_REVIEW_REQUIRED", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 检查原冻结修订，列出差异、全部保存查询修订及相关看板影响，不运行数据查询。
     */
    @PostMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications/{id}/review", consumes = {
            "application/json", "application/*+json"})
    PublicationReview.Result reviewPublication(@PathVariable String graph, @PathVariable String id,
                                               HttpServletRequest request) throws IOException, SQLException {
        var body = requests.read(request, PublicationRequest.class);
        try {
            return workbench.reviewPublication(graph, id, body.modelRevision());
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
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
            throw WorkbenchRequests.invalid(error);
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
            throw WorkbenchRequests.invalid(error);
        }
    }

    /**
     * 按 UUID 字典序分页读取可恢复的发布记录；默认 20，最多 100，after 为排他游标。
     */
    @GetMapping("/graphs/{graph:[a-z][a-z0-9-]{0,63}}/publications")
    WorkbenchService.Publications publications(@PathVariable String graph, @RequestParam(required = false) String after,
                                               @RequestParam(defaultValue = "20") String limit) throws IOException {
        try {
            return workbench.publications(graph, after, WorkbenchRequests.limit(limit));
        } catch (IllegalArgumentException error) {
            throw WorkbenchRequests.invalid(error);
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
            throw WorkbenchRequests.invalid(error);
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
            throw WorkbenchRequests.invalid(error);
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
            throw WorkbenchRequests.invalid(error);
        }
    }
}
