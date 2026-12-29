package org.ontograph.service;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;

import org.ontograph.api.vo.response.SchemaVersionsResponse;
import org.ontograph.metadata.DorisCatalog;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.workbench.DraftInspection;
import org.ontograph.workbench.WorkbenchDocuments;

/**
 * 图映射发布领域服务。
 * <p>负责已发布版本、冻结模型发布、回滚和发布幂等恢复；不负责Cypher查询、探索或工作台资产分析。
 * Doris连接和并发额度由DorisMetadataExecution统一管理。
 */
final class GraphPublicationService {
    private final MappingStore mappings;
    private final DorisMetadataExecution metadata;

    GraphPublicationService(MappingStore mappings, DorisMetadataExecution metadata) {
        this.mappings = mappings;
        this.metadata = metadata;
    }

    GraphService.PublishedSchema publish(String graph, Schema schema, Long expectedVersion)
            throws IOException, SQLException {
        MappingStore.validateGraph(graph);
        Schema.validate(schema);
        mappings.checkExpected(graph, expectedVersion);
        return metadata.run(Operation.PUBLISH, connection -> {
            var published = mappings.publish(graph, schema, expectedVersion, connection);
            return new GraphService.PublishedSchema(published.version(), published.schema(), graph);
        });
    }

    GraphService.PublishedSchema publishModel(
            String graph,
            Schema schema,
            SchemaPublication publication,
            WorkbenchDocuments.Editor editor,
            Map<String, Map<String, String>> expectedColumns)
            throws IOException, SQLException {
        Schema.validate(schema);
        var committed = mappings.committedPublication(graph, schema, publication);
        if (committed != null)
            return new GraphService.PublishedSchema(committed.version(), committed.schema(), graph);
        return metadata.run(Operation.PUBLISH_MODEL, connection -> {
            var published = mappings.publishModel(
                    graph,
                    schema,
                    publication,
                    editor == null && expectedColumns == null
                            ? null
                            : columns -> {
                        if (editor != null) DraftInspection.requireExpectedTypes(schema, editor, columns);
                        if (expectedColumns != null
                            && !expectedColumns.equals(reviewTypes(schema, columns))) {
                            throw new MetadataFailure(
                                    MetadataFailure.Reason.VERSION_CONFLICT,
                                    "Doris列类型已变化，请重新生成发布差异和影响报告");
                        }
                    },
                    connection);
            return new GraphService.PublishedSchema(published.version(), published.schema(), graph);
        });
    }

    GraphService.PreparedPublication preparePublication(
            String graph,
            Schema schema,
            SchemaPublication publication,
            WorkbenchDocuments.Editor editor,
            Map<String, Map<String, String>> expectedColumns)
            throws IOException, SQLException {
        Schema.validate(schema);
        var committed = mappings.committedPublication(graph, schema, publication);
        if (committed != null)
            return () -> new GraphService.PublishedSchema(committed.version(), committed.schema(), graph);
        return metadata.run(Operation.PREPARE_PUBLICATION, connection -> {
            var prepared = mappings.prepareModel(
                    graph,
                    schema,
                    publication,
                    columns -> {
                        DraftInspection.requireExpectedTypes(schema, editor, columns);
                        if (!expectedColumns.equals(reviewTypes(schema, columns))) {
                            throw new MetadataFailure(
                                    MetadataFailure.Reason.VERSION_CONFLICT,
                                    "Doris列类型已变化，请重新生成发布差异和影响报告");
                        }
                    },
                    connection);
            return () -> {
                var result = prepared.commit();
                return new GraphService.PublishedSchema(result.version(), result.schema(), graph);
            };
        });
    }

    SchemaPublication.Result publication(String graph, String id) throws IOException {
        return mappings.publication(graph, id);
    }

    GraphService.PublishedSchema schemaVersion(String graph, long version) throws IOException {
        var published = mappings.version(graph, version);
        return new GraphService.PublishedSchema(published.version(), published.schema(), graph);
    }

    SchemaPublication publicationAtVersion(String graph, long version) throws IOException {
        return mappings.version(graph, version).publication();
    }

    SchemaVersionsResponse schemaVersions(String graph, Long beforeVersion, int limit)
            throws IOException {
        var page = mappings.versions(graph, beforeVersion, limit);
        return new SchemaVersionsResponse(
                page.currentVersion(),
                page.versions().stream()
                        .map(version -> new SchemaVersionsResponse.Version(version, version == page.currentVersion()))
                        .toList(),
                page.nextBeforeVersion());
    }

    GraphService.PublishedSchema rollback(String graph, long version, long expectedVersion)
            throws IOException, SQLException {
        if (version < 1 || expectedVersion < 1)
            throw new IllegalArgumentException("version 和 expectedVersion 必须为正整数");
        mappings.version(graph, version);
        mappings.checkExpected(graph, expectedVersion);
        return metadata.run(Operation.ROLLBACK, connection -> {
            var published = mappings.rollback(graph, version, expectedVersion, connection);
            return new GraphService.PublishedSchema(published.version(), published.schema(), graph);
        });
    }

    static Map<String, Map<String, String>> reviewTypes(
            Schema schema, Map<String, Map<String, String>> columns) {
        var types = new TreeMap<String, Map<String, String>>();
        assetTypes("VERTEX", schema.vertices(), columns, types);
        assetTypes("EDGE", schema.edges(), columns, types);
        return types;
    }

    static void assetTypes(
            String target,
            Map<String, Schema.Mapping> values,
            Map<String, Map<String, String>> tables,
            Map<String, Map<String, String>> result) {
        values.forEach(
                (label, mapping) -> {
                    var types = new TreeMap<String, String>();
                    var columns = tables.get(mapping.source().key());
                    var keys = java.util.List.of(mapping.ids(), mapping.sources(), mapping.targets());
                    var names = java.util.List.of("id", "src", "dst");
                    for (int kind = 0; kind < keys.size(); kind++) {
                        for (int part = 0; part < keys.get(kind).size(); part++) {
                            types.put(
                                    names.get(kind) + "." + part,
                                    columns.get(keys.get(kind).get(part))
                                            .toLowerCase(java.util.Locale.ROOT)
                                            .replace(" ", ""));
                        }
                    }
                    mapping.properties()
                            .forEach(
                                    (name, column) ->
                                            types.put(
                                                    "property." + name,
                                                    column == null
                                                            ? "UNMAPPED"
                                                            : columns.get(column)
                                                              .toLowerCase(java.util.Locale.ROOT)
                                                              .replace(" ", "")));
                    result.put(target + ":" + label, types);
                });
    }
}
