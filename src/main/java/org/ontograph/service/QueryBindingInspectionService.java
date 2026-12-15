package org.ontograph.service;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService.PublishedSchema;
import org.ontograph.workbench.DraftInspection;
import org.ontograph.workbench.LogicalModel;
import org.ontograph.workbench.PublicationReview;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchDocuments;

/** 查询绑定与发布影响的源端分析；只编译和检查列，不执行业务查询或保存工作台文档。 */
final class QueryBindingInspectionService {
    private final DataSource dataSource;
    private final QueryAdmission querySlots;
    private final DorisMetadataExecution metadataExecution;
    private final TraversalLimits traversalLimits;
    private final ShortestPathLimits shortestLimits;
    private final QueryResultLimits resultLimits;

    QueryBindingInspectionService(DataSource dataSource, Semaphore querySlots, DorisMetadataExecution metadataExecution,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits) {
        this(dataSource, new QueryAdmission(querySlots, QueryAdmissionLimits.IMMEDIATE), metadataExecution,
                traversalLimits, shortestLimits, resultLimits);
    }

    QueryBindingInspectionService(DataSource dataSource, QueryAdmission querySlots, DorisMetadataExecution metadataExecution,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits) {
        this.dataSource = dataSource;
        this.querySlots = querySlots;
        this.metadataExecution = metadataExecution;
        this.traversalLimits = traversalLimits;
        this.shortestLimits = shortestLimits;
        this.resultLimits = java.util.Objects.requireNonNull(resultLimits, "结果行数配置不能为空");
    }

    /** 一次执行额度和连接完成完整影响分析；物理表元数据在本次报告内共享，不跨请求缓存。 */
    PublicationReview.Analysis reviewModel(WorkbenchDocuments.Draft candidate, PublishedSchema current,
            List<PublicationReview.Inspection> queries, long deadline) throws SQLException {
        WorkbenchDocuments.validate(candidate);
        var cancellation = new QueryCancellation();
        return metadataExecution.run(Operation.PUBLICATION_REVIEW, cancellation, (db, activeCancellation) -> {
            var cache = new java.util.HashMap<String, Map<String, String>>();
            var validation = LogicalModel.report(candidate, DraftInspection.inspect(candidate.schema(),
                    candidate.editor(), db, deadline, activeCancellation, cache));
            var before = new java.util.LinkedHashMap<String, PublicationReview.Assessment>();
            var after = new java.util.LinkedHashMap<String, PublicationReview.Assessment>();
            for (var query : queries) {
                if (System.nanoTime() - deadline >= 0)
                    throw new java.sql.SQLTimeoutException("发布影响分析预算已耗尽");
                before.put(query.key(),
                        current == null ? new PublicationReview.Assessment(null, "图尚未发布")
                                : reviewQuery(current.schema(), current.version(), query, db, cache, deadline,
                                        activeCancellation));
                after.put(query.key(), !validation.valid() ? new PublicationReview.Assessment(null, "候选模型未通过完整校验")
                        : reviewQuery(candidate.schema(), 0, query, db, cache, deadline, activeCancellation));
            }
            return new PublicationReview.Analysis(validation,
                    validation.valid() ? GraphPublicationService.reviewTypes(candidate.schema(), cache) : Map.of(),
                    before, after);
        });
    }

    private PublicationReview.Assessment reviewQuery(Schema schema, long version, PublicationReview.Inspection query,
            java.sql.Connection db, Map<String, Map<String, String>> cache, long deadline,
            QueryCancellation cancellation) throws SQLException {
        try {
            var analysis = Compiler.analyze(schema, query.cypher(), query.parameters(), resultLimits.probeRows(),
                    traversalLimits, shortestLimits, resultLimits.maxListValues());
            if (query.declaration() != null)
                QueryAssets.names(query.declaration(), analysis.parameters());
            var bindings = analysis.bindings();
            MappingStore.validateColumns(new Schema(assetMappings(bindings.vertices()), assetMappings(bindings.edges()),
                    bindings.identityLabels()), db, cache, deadline, cancellation);
            return new PublicationReview.Assessment(
                    new QueryAssets.Validation(version, bindings, GraphPublicationService.reviewTypes(bindings, cache)),
                    null);
        } catch (IllegalArgumentException error) {
            return new PublicationReview.Assessment(null, error.getMessage());
        }
    }

    /** 查询资产分析与元数据读取共用一个额度，不执行业务查询，也不嵌套认领额度。 */
    QueryAssets.Validation validateAsset(PublishedSchema published, QueryAssets.Content content,
            Map<String, Object> parameters) throws SQLException {
        return validateAsset(published, content, parameters, new QueryCancellation());
    }

    QueryAssets.Validation validateAsset(PublishedSchema published, QueryAssets.Content content,
            Map<String, Object> parameters, QueryCancellation cancellation) throws SQLException {
        java.util.Objects.requireNonNull(cancellation, "取消上下文不能为空");
        cancellation.check();
        CypherSyntax.validateText(content.cypher());
        // 此入口先编译后借连接，额度必须覆盖编译，不能改用先借连接的短元数据作用域。
        querySlots.acquire(cancellation);
        try {
            var analysis = Compiler.analyze(published.schema(), content.cypher(), parameters, resultLimits.probeRows(),
                    traversalLimits, shortestLimits, resultLimits.maxListValues());
            cancellation.check();
            QueryAssets.names(content, analysis.parameters());
            var bindings = analysis.bindings();
            var vertices = assetMappings(bindings.vertices());
            var edges = assetMappings(bindings.edges());
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            var db = dataSource.getConnection();
            try (var closedConnection = cancellation.closing(db)) {
                var tables = new java.util.HashMap<String, Map<String, String>>();
                cancellation.check();
                MappingStore.validateColumns(new Schema(vertices, edges, bindings.identityLabels()), db, tables,
                        deadline, cancellation);
                var types = new java.util.TreeMap<String, Map<String, String>>();
                GraphPublicationService.assetTypes("VERTEX", bindings.vertices(), tables, types);
                GraphPublicationService.assetTypes("EDGE", bindings.edges(), tables, types);
                return new QueryAssets.Validation(published.version(), bindings, types);
            }
        } finally {
            querySlots.release();
        }
    }

    private static Map<String, Schema.Mapping> assetMappings(Map<String, Schema.Mapping> values) {
        var result = new java.util.LinkedHashMap<String, Schema.Mapping>();
        values.forEach((label, mapping) -> {
            var properties = new java.util.LinkedHashMap<String, String>();
            mapping.properties().forEach((name, column) -> {
                if (column != null)
                    properties.put(name, column);
            });
            result.put(label, new Schema.Mapping(mapping.table(), null, mapping.from(), mapping.to(), null, null,
                    properties, mapping.ids(), mapping.srcColumns(), mapping.dstColumns()));
        });
        return result;
    }
}
