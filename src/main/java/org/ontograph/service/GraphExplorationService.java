package org.ontograph.service;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.exploration.NeighborExpansion;
import org.ontograph.exploration.PathExploration;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.SourcePolicy;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.observability.QueryObservation;
import org.ontograph.service.GraphService.PublishedSchema;
import org.ontograph.service.GraphService.Result;

/**
 * 身份定位、邻居分页和两点路径准备；版本及游标状态只属于当前服务实例。
 */
final class GraphExplorationService {
    private java.util.function.Consumer<Schema> access =
            SourcePolicy.SINGLE::check;

    void access(java.util.function.Consumer<Schema> access) {
        this.access = access;
    }

    private final MappingStore mappings;
    private final DorisQueryExecution execution;
    private final ShortestPathLimits shortestLimits;

    GraphExplorationService(MappingStore mappings, DorisQueryExecution execution, ShortestPathLimits shortestLimits) {
        this.mappings = mappings;
        this.execution = execution;
        this.shortestLimits = shortestLimits;
    }

    private final NeighborExpansion neighborExpansion = new NeighborExpansion();

    /**
     * 画布节点定位不依赖公开属性，使用同一资源作用域完成原生键与成员检查。
     */
    Result lookupVertex(String graph, long version, String elementId, String label, QueryCancellation cancellation)
            throws IOException, SQLException {
        var published = explorationSchema(graph, version);
        var target = ElementLookup.decode(graph, published.schema(), elementId, label);
        var selected = target.selected(published.schema());
        return execution.explore(published, selected, "ELEMENT_LOOKUP", cancellation, (columns, runner) -> {
            var vertex = ElementLookup.read(selected, target, columns, execution.resultBudget(), runner);
            return new NeighborExpansion.Rows(List.of("vertex"), List.of(List.of(vertex)), null, 0, 0);
        }).result();
    }

    /**
     * 每页按稳定边键定位，不使用OFFSET；页游标不会跨图、版本、服务实例或筛选条件复用。
     */
    NeighborExpansion.Page neighbors(String graph, long version, String elementId, String label,
                                     NeighborExpansion.Direction direction, List<String> types, int limit, String cursor,
                                     QueryCancellation cancellation) throws IOException, SQLException {
        var published = explorationSchema(graph, version);
        var request = neighborExpansion.prepare(graph, version, published.schema(), elementId, label, direction, types,
                limit, cursor);
        return execution.explore(published, request.schema(), "NEIGHBOR_EXPANSION", cancellation,
                (columns, runner) -> neighborExpansion.read(request, columns, runner, execution.resultBudget()));
    }

    /**
     * 两点探索不经公开属性匹配，端点、BFS与回填共享本次版本、连接和最短路径配置。
     */
    Result explorePath(String graph, long version, String startId, String startLabel, String finishId,
                       String finishLabel, NeighborExpansion.Direction direction, List<String> types, int maxHops,
                       QueryCancellation cancellation) throws IOException, SQLException {
        var published = explorationSchema(graph, version);
        var request = PathExploration.prepare(graph, published.schema(), startId, startLabel, finishId, finishLabel,
                direction, types, maxHops);
        return execution.explore(published, request.schema(), "PATH_EXPLORATION", cancellation,
                        shortestLimits.timeoutMs(), QueryObservation.Mode.SHORTEST,
                        (columns, runner) -> PathExploration.read(request, columns, runner, cancellation, shortestLimits,
                                execution.executionLimits()))
                .result();
    }

    /**
     * 旧画布不能解释新映射下的元素身份；版本不一致时要求用户显式重新查询。
     */
    private PublishedSchema explorationSchema(String graph, long version) throws IOException {
        if (version < 1)
            throw new IllegalArgumentException("mappingVersion必须为正整数");
        var stored = mappings.current(graph);
        if (stored == null)
            throw new MetadataFailure(MetadataFailure.Reason.GRAPH_NOT_FOUND, "图尚未发布");
        var published = new PublishedSchema(stored.version(), stored.schema(), graph);
        if (published.version() != version)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "映射版本已变化，请清空旧画布并重新查询");
        access.accept(published.schema());
        return published;
    }

}
