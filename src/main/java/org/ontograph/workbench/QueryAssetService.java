package org.ontograph.workbench;

import java.io.IOException;
import java.sql.SQLException;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.service.GraphService;

/**
 * 查询资产的固定修订、映射依赖检查与执行；复用工作台存储和同一GraphService。
 */
final class QueryAssetService {
    private final WorkbenchStore store;
    private final GraphService graphs;
    private final ObjectMapper assetJson;

    QueryAssetService(WorkbenchStore store, GraphService graphs, ObjectMapper assetJson) {
        this.store = store;
        this.graphs = graphs;
        this.assetJson = assetJson;
    }

    QueryAssets.Page queries(String graph, String after, int limit) throws IOException {
        return store.queries(graph, after, limit);
    }

    QueryAssets.Revision queryAsset(String graph, String id, Long revision) throws IOException {
        var asset = revision == null ? store.query(graph, id) : store.query(graph, id, revision);
        // 旧修订的 validation 含物理库表，当前映射可能已迁走，不能用新库的权限代替。
        if (asset != null) graphs.requireReadable(asset.validation().bindings());
        return asset;
    }

    QueryAssets.History queryHistory(String graph, String id, Long before, int limit) throws IOException {
        return store.queryHistory(graph, id, before, limit);
    }

    QueryAssets.Revision saveQuery(String graph, String id, long expected, long mappingVersion, QueryAssets.Content content) throws IOException, SQLException {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        if (expected < 0 || mappingVersion < 1) throw new IllegalArgumentException("查询修订或映射版本不合法");
        QueryAssets.validate(content, assetJson);
        var published = assetSchema(graph, mappingVersion);
        var validation = graphs.validateAsset(published, content, QueryAssets.resolve(content, java.util.Map.of(), assetJson, true));
        return store.coordinated(java.util.Set.of(graph), () -> {
            checkVersion(graph, mappingVersion);
            return store.query(graph, id, expected, content, validation);
        });
    }

    GraphService.PublishedSchema assetSchema(String graph, long version) throws IOException {
        var published = graphs.schema(graph).orElseThrow(() -> new MetadataFailure(MetadataFailure.Reason.GRAPH_NOT_FOUND, "图尚未发布"));
        if (published.version() != version)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "映射版本已变化，当前version为 " + published.version());
        return published;
    }

    /** 锁内只重核版本，不能持有共享元数据库事务等待 Doris。 */
    void checkVersion(String graph, long version) throws IOException {
        if (!graphs.multiDatabaseEnabled()) {
            assetSchema(graph, version);
            return;
        }
        var actual = graphs.publishedVersions(java.util.Set.of(graph)).get(graph);
        if (actual == null) throw new MetadataFailure(MetadataFailure.Reason.GRAPH_NOT_FOUND, "图尚未发布");
        if (actual != version)
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "映射版本已变化，当前version为 " + actual);
    }

    QueryAssets.Revision requireQuery(String graph, String id, long revision) throws IOException {
        var asset = queryAsset(graph, id, revision);
        if (asset == null) throw new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "查询资产或修订不存在");
        return asset;
    }

    QueryAssets.Inspection inspectQuery(String graph, String id, long revision, long version, String parameters) throws IOException, SQLException {
        var asset = requireQuery(graph, id, revision);
        var published = assetSchema(graph, version);
        var values = QueryAssets.resolve(asset.content(), QueryAssets.supplied(assetJson, parameters), assetJson, false);
        return inspectQuery(asset, published, values);
    }

    private QueryAssets.Inspection inspectQuery(QueryAssets.Revision asset, GraphService.PublishedSchema published, java.util.Map<String, Object> values) throws IOException, SQLException {
        return inspectQuery(asset, published, values, null);
    }

    private QueryAssets.Inspection inspectQuery(QueryAssets.Revision asset, GraphService.PublishedSchema published, java.util.Map<String, Object> values, QueryCancellation cancellation) throws IOException, SQLException {
        QueryAssets.Validation current;
        try {
            current = cancellation == null ? graphs.validateAsset(published, asset.content(), values) : graphs.validateAsset(published, asset.content(), values, cancellation);
        } catch (IllegalArgumentException error) {
            return new QueryAssets.Inspection(asset.id(), asset.revision(), published.version(), QueryAssets.Status.NEEDS_REPAIR, error.getMessage(), null, asset.validation(), null);
        }
        boolean bindings = asset.validation().bindings().equals(current.bindings());
        boolean types = asset.validation().columnTypes().equals(current.columnTypes());
        var status = !types ? QueryAssets.Status.NEEDS_REPAIR : bindings ? QueryAssets.Status.READY : QueryAssets.Status.REVIEW_REQUIRED;
        String message = switch (status) {
            case READY -> "当前映射兼容，源数据仍可能变化";
            case REVIEW_REQUIRED -> "依赖的表、列、端点或身份绑定已变化，请核对口径后按当前映射试跑";
            case NEEDS_REPAIR -> "依赖列类型或标签范围已变化，请修复或重新保存查询修订";
        };
        return new QueryAssets.Inspection(asset.id(), asset.revision(), published.version(), status, message, store.bindingDigest(current), asset.validation(), current);
    }

    GraphService.Result executeQuery(String graph, String id, long revision, long version, String parameters, String acceptedBinding) throws IOException, SQLException {
        return executeQuery(graph, id, revision, version, parameters, acceptedBinding, null);
    }

    GraphService.Result executeQuery(String graph, String id, long revision, long version, String parameters, String acceptedBinding, QueryCancellation cancellation) throws IOException, SQLException {
        if (cancellation != null) cancellation.check();
        var asset = requireQuery(graph, id, revision);
        var published = assetSchema(graph, version);
        var values = QueryAssets.resolve(asset.content(), QueryAssets.supplied(assetJson, parameters), assetJson, false);
        var inspection = inspectQuery(asset, published, values, cancellation);
        if (inspection.status() == QueryAssets.Status.NEEDS_REPAIR)
            throw new QueryAssets.ReviewRequired(inspection.message());
        if (inspection.status() == QueryAssets.Status.REVIEW_REQUIRED && !inspection.bindingDigest().equals(acceptedBinding))
            throw new QueryAssets.ReviewRequired(inspection.message());
        // 映射在检查后发布时仍执行刚刚检查的快照，结果version明确标记实际使用的映射。
        return cancellation == null ? graphs.query(published, asset.content().cypher(), values) : graphs.query(published, asset.content().cypher(), values, cancellation);
    }

    long currentMapping(String graph) throws IOException {
        return graphs.schema(graph).orElseThrow(() -> new MetadataFailure(MetadataFailure.Reason.GRAPH_NOT_FOUND, "图尚未发布")).version();
    }
}
