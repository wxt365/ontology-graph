package org.ontograph.api;

import java.io.IOException;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import org.ontograph.analysis.AnalysisFailure;
import org.ontograph.analysis.AnalysisJob;
import org.ontograph.analysis.AnalysisJobs;
import org.ontograph.analysis.WccProjection;
import org.ontograph.metadata.Schema;

/** 异步WCC接口。提交只确认持久接收，不等待结果；所有读取和取消均核对主体及归属。 */
@RestController
@RequestMapping("/workbench/api/graphs/{graph}/analysis")
public final class AnalysisController {
    /** 取消只接受空正文或空对象，不允许控制通道携带大型业务报文。 */
    private static final int CONTROL_BYTES = 4096;
    private final AnalysisJobs jobs;
    private final ObjectMapper json;
    private final HttpRequestLimits requests;

    public AnalysisController(AnalysisJobs jobs, ObjectMapper json, HttpRequestLimits requests) {
        this.jobs = jobs; this.json = Schema.strictMapper(json); this.requests = requests;
    }

    @ModelAttribute
    void noStore(jakarta.servlet.http.HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }

    /** 列举指定节点的已保留作业；不访问Doris，不自动创建或恢复执行。 */
    @GetMapping
    AnalysisJob.Listing list(@PathVariable String graph, @RequestParam(required = false) String node,
                             @RequestParam(required = false) String after, @RequestParam(defaultValue = "20") int limit,
                             HttpServletRequest request) throws IOException {
        return jobs.list(graph, node == null ? jobs.ownerNode() : node, subject(request), after, limit);
    }

    /** 调用方先生成UUID；相同输入重试同一ID返回原作业，输入不同返回409。 */
    @PutMapping(path = "/{node}/{id}", consumes = {"application/json", "application/*+json"})
    ResponseEntity<AnalysisJob.Status> submit(@PathVariable String graph, @PathVariable String node, @PathVariable String id,
                                              HttpServletRequest request) throws IOException {
        var projection = json.readValue(requests.read(request), WccProjection.class);
        return ResponseEntity.accepted().header("Cache-Control", "no-store")
                .body(jobs.submit(graph, node, id, subject(request), projection));
    }

    /** 返回持久状态和实际进度；源端/网络失败不等于已取消。 */
    @GetMapping("/{node}/{id}")
    AnalysisJob.Status status(@PathVariable String graph, @PathVariable String node, @PathVariable String id,
                              HttpServletRequest request) throws IOException {
        return jobs.status(graph, node, id, subject(request));
    }

    /** 排队立即取消；在途任务须等待资源关闭后才返回最终CANCELLED。 */
    @PostMapping("/{node}/{id}/cancel")
    AnalysisJob.Status cancel(@PathVariable String graph, @PathVariable String node, @PathVariable String id,
                              HttpServletRequest request) throws IOException {
        int limit = Math.min(CONTROL_BYTES, requests.bytes());
        if (request.getContentLengthLong() > limit) throw new GraphController.Failure(413, "BODY_TOO_LARGE", "取消正文超过控制报文上限");
        byte[] bytes = request.getInputStream().readNBytes(limit + 1);
        if (bytes.length > limit) throw new GraphController.Failure(413, "BODY_TOO_LARGE", "取消正文超过控制报文上限");
        if (bytes.length > 0) {
            var body = json.readTree(bytes);
            if (body == null || !body.isObject() || !body.isEmpty()) throw new IllegalArgumentException("取消仅接受空正文或空JSON对象");
        }
        return jobs.cancel(graph, node, id, subject(request));
    }

    /** 成功后按绑定作业/输入摘要的游标读取结果；未成功或到期不返回部分内容。 */
    @GetMapping("/{node}/{id}/results")
    AnalysisJob.Page results(@PathVariable String graph, @PathVariable String node, @PathVariable String id,
                             @RequestParam(required = false) String after, @RequestParam(defaultValue = "100") int limit,
                             HttpServletRequest request) throws IOException {
        return jobs.page(graph, node, id, subject(request), after, limit);
    }

    /** 显式删除终态作业及结果，活动作业须先停止并确认。 */
    @DeleteMapping("/{node}/{id}")
    Map<String, Boolean> delete(@PathVariable String graph, @PathVariable String node, @PathVariable String id,
                                HttpServletRequest request) throws IOException {
        jobs.delete(graph, node, id, subject(request)); return Map.of("deleted", true);
    }

    private static String subject(HttpServletRequest request) {
        return request.getUserPrincipal() == null ? "anonymous-loopback" : request.getUserPrincipal().getName();
    }

    @ExceptionHandler(AnalysisFailure.class)
    ResponseEntity<Map<String, String>> failure(AnalysisFailure error) {
        return ResponseEntity.status(error.status()).body(Map.of("code", error.detail().code(), "message", error.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_ANALYSIS_REQUEST", "message", error.getMessage()));
    }
}
