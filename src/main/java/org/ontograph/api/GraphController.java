package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import org.ontograph.executor.QueryFailure;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.QualityCheckRequest;
import org.ontograph.api.vo.request.QueryRequest;
import org.ontograph.api.vo.request.SchemaRollbackRequest;
import org.ontograph.api.vo.response.QualityCheckResponse;
import org.ontograph.api.vo.response.SchemaVersionsResponse;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

/**
 * 提供图映射的发布、读取和只读查询接口，响应格式为 JSON。
 * 路径中的图标识以小写字母开头，之后可使用小写字母、数字和连字符，最长 64 个字符。
 */
@RestController
@RequestMapping(path = "/graphs/{graph:[a-z][a-z0-9-]{0,63}}", produces = MediaType.APPLICATION_JSON_VALUE)
@org.springframework.boot.context.properties.EnableConfigurationProperties(HttpRequestLimits.class)
class GraphController {
    private final HttpRequestLimits requestLimits;

    private final GraphService service;
    private final ObjectMapper json;
    private final Validator validator;
    private final HttpExecutions executions;

    GraphController(GraphService service, ObjectMapper json, Validator validator) {
        this(service, json, validator, new HttpExecutions(1024, 30000, 120000));
    }

    GraphController(GraphService service, ObjectMapper json, Validator validator, HttpExecutions executions) {
        this(service, json, validator, executions, HttpRequestLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    GraphController(GraphService service, ObjectMapper json, Validator validator, HttpExecutions executions,
            HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.service = service;
        this.executions = executions;
        this.validator = validator;
        // API 接受明确的 JSON 类型，不能将数值或布尔值静默转换成字段名或查询字符串。
        this.json = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        this.json.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        this.json.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    }

    /**
     * 校验图映射引用的 Doris 表、视图、列和边端点类型，然后发布新版本。
     * 首次成功发布的版本为 1，之后每次成功发布递增 1。校验失败时继续使用原版本。
     *
     * @param graph 路径中的图标识
     * @param expectedVersion 必填的当前版本前提，0 仅允许首次创建；不匹配返回 409
     * @param request JSON 请求体包含顶点映射 {@code vertices}、边映射 {@code edges}
     *                及可选的顶点身份标签映射 {@code identityLabels}
     * @return HTTP 200，响应包含发布后的 {@code version} 和 {@code schema}
     * @throws Failure 映射无效时返回 400，请求体超过配置上限（默认1 MiB）时返回413
     * @throws IOException 请求 JSON 无效时返回 400，其他读取或保存失败时返回 500
     * @throws SQLException Doris 元数据读取失败时返回 502，超时时返回 504
     */
    @PutMapping(path = "/schema", consumes = { "application/json", "application/*+json" })
    GraphService.PublishedSchema publish(@PathVariable("graph") String graph,
            @RequestParam(name = "expectedVersion", required = false) String expectedVersion,
            HttpServletRequest request) throws IOException, SQLException {
        try {
            var schema = Schema.validate(read(request, Schema.class));
            if (expectedVersion == null) throw new IllegalArgumentException("发布映射必须指定 expectedVersion");
            return service.publish(graph, schema, number(expectedVersion, "expectedVersion", 0));
        } catch (IllegalArgumentException e) {
            throw new Failure(400, "INVALID_SCHEMA", e.getMessage());
        }
    }

    /**
     * 读取指定图当前生效的映射版本及定义。
     *
     * @param graph 路径中的图标识
     * @return HTTP 200，响应包含当前的 {@code version} 和 {@code schema}
     * @throws Failure 图尚未发布时返回 404
     * @throws IOException 读取映射文件失败时返回 500
     */
    @GetMapping("/schema")
    GraphService.PublishedSchema schema(@PathVariable("graph") String graph) throws IOException {
        return service.schema(graph).orElseThrow(() -> new Failure(404, "GRAPH_NOT_FOUND", "图尚未发布"));
    }

    /**
     * 按版本号倒序读取历史摘要，默认 20 项，最多 100 项，不访问 Doris。
     * beforeVersion 为排他游标，nextBeforeVersion 为 null 表示没有下一页。
     *
     * @param graph 图标识
     * @param beforeVersion 可选的正整数版本上界
     * @param limit 单页数量，1～100
     * @return HTTP 200，包含观察到的 currentVersion、versions 和下一页游标
     * @throws MetadataFailure 图不存在时返回 404
     * @throws Failure 分页参数不合法时返回 400
     * @throws IOException 历史文件损坏或读取失败时返回 500
     */
    @GetMapping("/schema/versions")
    SchemaVersionsResponse versions(@PathVariable("graph") String graph,
            @RequestParam(name = "beforeVersion", required = false) String beforeVersion,
            @RequestParam(name = "limit", required = false) String limit) throws IOException {
        try {
            long size = number(limit == null ? "20" : limit, "limit", 1);
            if (size > 100)
                throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
            return service.schemaVersions(graph,
                    beforeVersion == null ? null : number(beforeVersion, "beforeVersion", 1), (int) size);
        } catch (IllegalArgumentException error) {
            throw new Failure(400, "INVALID_SCHEMA_VERSION", error.getMessage());
        }
    }

    /**
     * 读取指定已提交版本的完整映射；不会切换当前版本，也不验证当前 Doris 表是否仍存在。
     *
     * @param graph 图标识
     * @param version 正整数历史版本号
     * @return HTTP 200，响应包含历史 version 和 schema
     * @throws MetadataFailure 图或历史版本不存在时返回 404
     * @throws Failure 版本参数不合法时返回 400
     * @throws IOException 文件损坏或读取失败时返回 500
     */
    @GetMapping("/schema/versions/{version}")
    GraphService.PublishedSchema version(@PathVariable("graph") String graph, @PathVariable("version") String version)
            throws IOException {
        try {
            return service.schemaVersion(graph, number(version, "version", 1));
        } catch (IllegalArgumentException error) {
            throw new Failure(400, "INVALID_SCHEMA_VERSION", error.getMessage());
        }
    }

    /**
     * 将历史映射重新校验并发布为新版本，版本号始终递增，不直接倒退当前指针。
     *
     * @param graph 图标识
     * @param request JSON 请求体包含正整数 version（恢复来源）和 expectedVersion（观察到的当前版本）
     * @return HTTP 200，返回新发布的 version 和恢复后的 schema
     * @throws MetadataFailure 图/版本不存在返回 404，版本冲突返回 409，存储正忙返回 503
     * @throws Failure 请求或历史映射已不满足当前 Doris 表列合同返回 400
     * @throws IOException 读取或保存失败返回 500；应重读当前版本确认是否已提交
     * @throws SQLException Doris 元数据失败返回 502/504
     */
    @PostMapping(path = "/schema/rollback", consumes = { "application/json", "application/*+json" })
    GraphService.PublishedSchema rollback(@PathVariable("graph") String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, SchemaRollbackRequest.class);
        if (body == null || !validator.validate(body).isEmpty())
            throw new Failure(400, "INVALID_SCHEMA_ROLLBACK", "version 和 expectedVersion 必须为正整数");
        try {
            return service.rollback(graph, body.version(), body.expectedVersion());
        } catch (IllegalArgumentException error) {
            throw new Failure(400, "INVALID_SCHEMA_ROLLBACK", error.getMessage());
        }
    }

    private static long number(String value, String name, int minimum) {
        try {
            if (!value.matches("[0-9]{1,19}"))
                throw new NumberFormatException();
            long result = Long.parseLong(value);
            if (result < minimum)
                throw new NumberFormatException();
            return result;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(name + " 必须为不小于 " + minimum + " 的 64 位整数");
        }
    }

    /**
     * 对当前映射执行显式的数据质量检查，不修改数据或发布版本。
     *
     * @param graph 图标识
     * @param request JSON 中 vertices/edges 指定标签范围；null 或省略选择全部，空列表选择零个。
     *                checks 指定 NULL_ID、DUPLICATE_ID、DANGLING_SOURCE、DANGLING_TARGET、IDENTITY_SUBSET；
     *                预算 timeoutMs 默认 5000、maxExamples 默认 5、maxChecks 默认 128
     * @return HTTP 200 的诊断报告，数据不合格时 valid=false；检查未全部完成时 complete=false、valid=null。
     *         未完成项保留明确状态及错误码，样例截断不截断完整问题计数
     * @throws Failure 选项或范围无效返回 400，图未发布返回 404，请求体过大返回 413
     * @throws Query.Busy 执行额度已满返回 503
     * @throws Query.ResultLimit 样例负载过大返回 422
     * @throws SQLException 借连接失败沿用 Doris 错误响应；逐项 SQL 失败记录在报告中
     * @throws IOException JSON 或映射读取失败
     */
    @PostMapping(path = "/quality/check", consumes = { "application/json", "application/*+json" })
    QualityCheckResponse checkQuality(@PathVariable("graph") String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, QualityCheckRequest.class);
        if (body == null)
            throw new Failure(400, "INVALID_QUALITY_CHECK", "质量检查请求必须是 JSON 对象");
        var violations = validator.validate(body);
        if (!violations.isEmpty())
            throw new Failure(400, "INVALID_QUALITY_CHECK",
                    violations.stream().map(value -> value.getPropertyPath() + " " + value.getMessage()).sorted()
                            .findFirst().orElseThrow());
        try {
            var options = body.options();
            return service.checkQuality(schema(graph), options);
        } catch (IllegalArgumentException error) {
            throw new Failure(400, "INVALID_QUALITY_CHECK", error.getMessage());
        }
    }

    /**
     * 使用当前发布的图映射执行一条只读 Cypher 查询。
     *
     * @param graph 路径中的图标识
     * @param request JSON 请求体包含非空的 {@code cypher} 和可选的 {@code parameters}。
     *                查询最多 65536 个字符，参数键名省略美元符号。标量值限数值或字符串；
     *                IN 可绑定一维数值/字符串列表，默认最多1000项，由graph.query.max-list-values控制；
     *                不接受 null、嵌套列表或映射，展开后的总绑定值另受独立预算限制
     * @return HTTP 200，响应包含实际使用的 {@code version}、列名 {@code columns}、
     *         结果行 {@code rows} 和截断标记 {@code truncated}。默认最多返回100000行，
     *         可通过 {@code graph.query.max-result-rows} 调整；超过配置上限时截断
     * @throws Failure 图尚未发布时返回 404，查询或参数无效时返回 400，请求体超过配置上限（默认1 MiB）时返回413
     * @throws Query.TraversalLimit 最短路径搜索超过顶点访问上限时返回 422
     * @throws IOException 请求 JSON 无效时返回 400，其他读取失败时返回 500
     * @throws SQLException Doris 查询失败时返回 502，超时时返回 504
     */
    @PostMapping(path = "/query", consumes = { "application/json", "application/*+json" })
    GraphService.Result query(@PathVariable("graph") String graph, HttpServletRequest request)
            throws IOException, SQLException {
        var body = read(request, QueryRequest.class);
        if (body == null)
            throw new Failure(400, "INVALID_QUERY", "cypher 不能为空");
        var violations = validator.validate(body);
        if (!violations.isEmpty()) {
            String message = violations.stream().map(v -> v.getPropertyPath() + " " + v.getMessage()).sorted()
                    .findFirst().orElseThrow();
            throw new Failure(400, "INVALID_QUERY", message);
        }
        // 一次请求只读取一次发布版本，查询计划和响应中的版本号使用同一份映射。
        try {
            String subject = request.getUserPrincipal() == null ? "anonymous-loopback" : request.getUserPrincipal().getName();
            if (request.getHeader(HttpExecutions.HEADER) == null)
                return service.query(schema(graph), body.cypher(), body.parameters(), new QueryCancellation(), subject);
            return ExecutionRequests.run(executions, graph, request,
                    cancellation -> service.query(schema(graph), body.cypher(), body.parameters(), cancellation, subject));
        } catch (IllegalArgumentException e) {
            throw new Failure(400, "INVALID_QUERY", e.getMessage());
        }
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        if (request.getParameterMap().containsKey("catalog") || request.getParameterMap().containsKey("database"))
            throw new Failure(400, "UNSUPPORTED_SOURCE_SCOPE", "请求参数不能覆盖映射的来源");
        byte[] bytes = requestLimits.read(request);
        return json.readValue(bytes, type);
    }

    static final class Failure extends RuntimeException {
        final int status;
        final String code;

        Failure(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}

/** 将查询、存储和 Doris 异常转换为 REST 错误码及简短说明。 */
@RestControllerAdvice
class GraphErrors {
    record ErrorBody(String code, String message) {
    }

    @ExceptionHandler(org.ontograph.workbench.QueryAssets.RevisionExpired.class)
    ResponseEntity<ErrorBody> expiredQuery(org.ontograph.workbench.QueryAssets.RevisionExpired error) {
        return failure(410, "QUERY_REVISION_EXPIRED", error.getMessage());
    }

    @ExceptionHandler(org.ontograph.analysis.AnalysisFailure.class)
    ResponseEntity<ErrorBody> analysis(org.ontograph.analysis.AnalysisFailure error) {
        return failure(error.status(), error.detail().code(), error.getMessage());
    }

    @ExceptionHandler(org.ontograph.cluster.ClusterFailure.class)
    ResponseEntity<ErrorBody> cluster(org.ontograph.cluster.ClusterFailure error) {
        return failure(error.status(), error.code(), error.getMessage());
    }

    @ExceptionHandler(HttpExecutions.Failure.class)
    ResponseEntity<ErrorBody> execution(HttpExecutions.Failure error) {
        return failure(error.status(), error.code(), error.getMessage());
    }

    @ExceptionHandler(QueryCancellation.Cancelled.class)
    ResponseEntity<ErrorBody> cancelled() {
        return failure(409, "QUERY_CANCELLED", "服务端查询已取消，请读取执行状态确认资源结束情况");
    }

    @ExceptionHandler(org.ontograph.exploration.ElementLookup.NotFound.class)
    ResponseEntity<ErrorBody> elementNotFound(org.ontograph.exploration.ElementLookup.NotFound error) {
        return failure(404, "ELEMENT_NOT_FOUND", error.getMessage());
    }

    @ExceptionHandler(MetadataFailure.class)
    ResponseEntity<ErrorBody> metadata(MetadataFailure error) {
        int status = switch (error.reason()) {
        case GRAPH_NOT_FOUND, VERSION_NOT_FOUND -> 404;
        case VERSION_CONFLICT -> 409;
        case STORE_BUSY, STORE_UNAVAILABLE, STORE_FROZEN -> 503;
        };
        String code = error.reason() == MetadataFailure.Reason.STORE_BUSY ? "SCHEMA_BUSY" : error.reason().name();
        return failure(status, code, error.getMessage());
    }

    @ExceptionHandler(GraphController.Failure.class)
    ResponseEntity<ErrorBody> request(GraphController.Failure error) {
        return failure(error.status, error.code, error.getMessage());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorBody> route() {
        return failure(404, "ROUTE_NOT_FOUND", "接口不存在");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorBody> method(HttpRequestMethodNotSupportedException error) {
        return ResponseEntity.status(405).headers(error.getHeaders())
                .body(new ErrorBody("METHOD_NOT_ALLOWED", "请求方法不受支持"));
    }

    @ExceptionHandler(JsonProcessingException.class)
    ResponseEntity<ErrorBody> json(JsonProcessingException error) {
        String path = "$";
        if (error instanceof JsonMappingException mapping) {
            for (var reference : mapping.getPath())
                path += reference.getFieldName() == null ? "[" + reference.getIndex() + "]"
                        : "." + reference.getFieldName();
        }
        if (path.endsWith(".catalog") || path.endsWith(".database"))
            return failure(400, "INVALID_SCHEMA", path + " 必须是非空来源标识符");
        return failure(400, "INVALID_JSON", path + " 的 JSON 类型、字段或结构不合法");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ErrorBody> mediaType() {
        return failure(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type 必须是 application/json 或 application/*+json");
    }

    @ExceptionHandler(Query.TraversalLimit.class)
    ResponseEntity<ErrorBody> traversal(Query.TraversalLimit error) {
        return failure(422, "TRAVERSAL_LIMIT", error.getMessage());
    }

    @ExceptionHandler(Query.ResultLimit.class)
    ResponseEntity<ErrorBody> resultLimit(Query.ResultLimit error) {
        return failure(422, "RESULT_LIMIT", error.getMessage());
    }

    @ExceptionHandler(Query.Busy.class)
    ResponseEntity<ErrorBody> busy(Query.Busy error) {
        return failure(503, "QUERY_BUSY", error.getMessage());
    }

    @ExceptionHandler(org.ontograph.metadata.SourceFailure.class)
    ResponseEntity<ErrorBody> source(org.ontograph.metadata.SourceFailure error) {
        return failure(error.status(), error.code(), error.getMessage());
    }

    @ExceptionHandler(SQLException.class)
    ResponseEntity<ErrorBody> doris(SQLException error) {
        if (org.ontograph.metadata.SourceFailure.denied(error))
            return source(org.ontograph.metadata.SourceFailure.denied());
        if (QueryFailure.classify(error, false) == QueryFailure.Kind.TIMEOUT)
            return failure(504, "QUERY_TIMEOUT", "Doris 查询超时");
        return failure(502, "DORIS_ERROR", "Doris 请求失败");
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<ErrorBody> io() {
        return failure(500, "IO_ERROR", "读取请求或保存映射失败");
    }

    private ResponseEntity<ErrorBody> failure(int status, String code, String message) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message));
    }
}
