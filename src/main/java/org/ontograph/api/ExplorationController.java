package org.ontograph.api;

import java.io.IOException;
import java.sql.SQLException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.api.vo.request.ElementLookupRequest;
import org.ontograph.api.vo.request.NeighborRequest;
import org.ontograph.api.vo.request.PathRequest;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.exploration.NeighborExpansion;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

/**
 * 实例图探索沿用查询认证、共享额度和可选执行标识；不接受任意 SQL。
 */
@RestController
@RequestMapping(path = "/workbench/api/graphs/{graph:[a-z][a-z0-9-]{0,63}}/exploration", produces = MediaType.APPLICATION_JSON_VALUE)
class ExplorationController {
    private final GraphService graphs;
    private final HttpExecutions executions;
    private final HttpRequestLimits requestLimits;
    private final ObjectMapper json;
    private final Validator validator;

    ExplorationController(GraphService graphs, HttpExecutions executions, ObjectMapper json, Validator validator) {
        this(graphs, executions, json, validator, HttpRequestLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    ExplorationController(GraphService graphs, HttpExecutions executions, ObjectMapper json, Validator validator, HttpRequestLimits requestLimits) {
        this.requestLimits = requestLimits;
        this.graphs = graphs;
        this.executions = executions;
        this.json = Schema.strictMapper(json).enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        this.validator = validator;
    }

    /**
     * 按已返回的顶点身份加载当前属性；版本变化返回409，点消失或非所选子标签成员返回404。
     */
    @PostMapping(path = "/vertex", consumes = {"application/json", "application/*+json"})
    GraphService.Result vertex(@PathVariable String graph, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, ElementLookupRequest.class);
        try {
            return ExecutionRequests.run(executions, graph, request,
                    cancellation -> graphs.lookupVertex(graph, body.mappingVersion(), body.elementId(), body.label(), cancellation));
        } catch (ElementLookup.NotFound error) {
            throw new GraphController.Failure(404, "ELEMENT_NOT_FOUND", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXPLORATION_REQUEST", error.getMessage());
        }
    }

    /**
     * 按边分页展开一跳邻居；仅非空nextCursor允许续页，自环一次、平行边分别计数。
     */
    @PostMapping(path = "/neighbors", consumes = {"application/json", "application/*+json"})
    NeighborExpansion.Page neighbors(@PathVariable String graph, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, NeighborRequest.class);
        try {
            return ExecutionRequests.run(executions, graph, request, cancellation -> graphs.neighbors(graph, body.mappingVersion(),
                    body.elementId(), body.label(), body.direction(), body.relationshipTypes(), body.limit() == null ? 20 : body.limit(), body.cursor(), cancellation));
        } catch (ElementLookup.NotFound error) {
            throw new GraphController.Failure(404, "ELEMENT_NOT_FOUND", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXPLORATION_REQUEST", error.getMessage());
        }
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] bytes = requestLimits.read(request);
        var body = json.readValue(bytes, type);
        if (body == null || !validator.validate(body).isEmpty())
            throw new GraphController.Failure(400, "INVALID_EXPLORATION_REQUEST", "必须指定有效的版本、顶点身份及探索条件");
        return body;
    }

    /**
     * 按两个完整身份查询一条有界最短路径；不可达为空行，端点消失404，版本变化409。
     */
    @PostMapping(path = "/path", consumes = {"application/json", "application/*+json"})
    GraphService.Result path(@PathVariable String graph, HttpServletRequest request) throws IOException, SQLException {
        var body = read(request, PathRequest.class);
        try {
            return ExecutionRequests.run(executions, graph, request, cancellation -> graphs.explorePath(graph, body.mappingVersion(),
                    body.start().elementId(), body.start().label(), body.finish().elementId(), body.finish().label(),
                    body.direction(), body.relationshipTypes(), body.maxHops(), cancellation));
        } catch (ElementLookup.NotFound error) {
            throw new GraphController.Failure(404, "ELEMENT_NOT_FOUND", error.getMessage());
        } catch (IllegalArgumentException error) {
            throw new GraphController.Failure(400, "INVALID_EXPLORATION_REQUEST", error.getMessage());
        }
    }
}
