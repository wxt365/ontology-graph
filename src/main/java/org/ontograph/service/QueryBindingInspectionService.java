package org.ontograph.service;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.parser.CypherSyntax;
import org.ontograph.planner.Compiler;
import org.ontograph.planner.ReachabilityProcedure;
import org.ontograph.planner.LocalGraphProcedures;
import org.ontograph.planner.WeightedShortestPathProcedure;
import org.ontograph.service.GraphService.PublishedSchema;
import org.ontograph.workbench.DraftInspection;
import org.ontograph.workbench.LogicalModel;
import org.ontograph.workbench.PublicationReview;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.ReachabilityAssets;
import org.ontograph.workbench.WorkbenchDocuments;

/** 查询绑定与发布影响的源端分析；只编译和检查列，不执行业务查询或保存工作台文档。 */
final class QueryBindingInspectionService {
    private final DataSource dataSource;
    private final QueryAdmission querySlots;
    private final DorisMetadataExecution metadataExecution;
    private final TraversalLimits traversalLimits;
    private final ShortestPathLimits shortestLimits;
    private final QueryResultLimits resultLimits;
    private final ReachabilityLimits reachabilityLimits;

    QueryBindingInspectionService(DataSource dataSource, Semaphore querySlots, DorisMetadataExecution metadataExecution,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits) {
        this(dataSource, new QueryAdmission(querySlots, QueryAdmissionLimits.IMMEDIATE), metadataExecution,
                traversalLimits, shortestLimits, resultLimits);
    }

    QueryBindingInspectionService(DataSource dataSource, QueryAdmission querySlots, DorisMetadataExecution metadataExecution,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits) {
        this(dataSource, querySlots, metadataExecution, traversalLimits, shortestLimits, resultLimits, ReachabilityLimits.DEFAULT);
    }

    QueryBindingInspectionService(DataSource dataSource, QueryAdmission querySlots, DorisMetadataExecution metadataExecution,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            ReachabilityLimits reachabilityLimits) {
        this.dataSource = dataSource;
        this.querySlots = querySlots;
        this.metadataExecution = metadataExecution;
        this.traversalLimits = traversalLimits;
        this.shortestLimits = shortestLimits;
        this.resultLimits = java.util.Objects.requireNonNull(resultLimits, "结果行数配置不能为空");
        this.reachabilityLimits = java.util.Objects.requireNonNull(reachabilityLimits, "影响范围配置不能为空");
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
                                : reviewQuery(current.graph(), current.schema(), current.version(), query, db, cache, deadline,
                                        activeCancellation));
                after.put(query.key(), !validation.valid() ? new PublicationReview.Assessment(null, "候选模型未通过完整校验")
                        : reviewQuery(current == null ? "default" : current.graph(), candidate.schema(), 0,
                                query, db, cache, deadline, activeCancellation));
            }
            return new PublicationReview.Analysis(validation,
                    validation.valid() ? GraphPublicationService.reviewTypes(candidate.schema(), cache) : Map.of(),
                    before, after);
        });
    }

    private PublicationReview.Assessment reviewQuery(String graph, Schema schema, long version, PublicationReview.Inspection query,
            java.sql.Connection db, Map<String, Map<String, String>> cache, long deadline,
            QueryCancellation cancellation) throws SQLException {
        try {
            // 候选发布只比较依赖；不把尚未提交的版本写入用户保存的options。
            var analysis = analyze(graph, schema, query.cypher(), query.parameters(), null);
            if (query.declaration() != null)
                QueryAssets.names(query.declaration(), analysis.parameters());
            var bindings = analysis.bindings();
            MappingStore.validateColumns(new Schema(assetMappings(bindings.vertices()), assetMappings(bindings.edges()),
                    bindings.identityLabels()), db, cache, deadline, cancellation);
            analysis.validateTypes(graph, cache);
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
            var analysis = analyze(published.graph(), published.schema(), content.cypher(), parameters, published.version());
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
                analysis.validateTypes(published.graph(), tables);
                var types = new java.util.TreeMap<String, Map<String, String>>();
                GraphPublicationService.assetTypes("VERTEX", bindings.vertices(), tables, types);
                GraphPublicationService.assetTypes("EDGE", bindings.edges(), tables, types);
                return new QueryAssets.Validation(published.version(), bindings, types);
            }
        } finally {
            querySlots.release();
        }
    }

    private record AssetAnalysis(Schema bindings, java.util.Set<String> parameters,
                                 WeightedShortestPathProcedure.Options weighted) {
        AssetAnalysis(Schema bindings, java.util.Set<String> parameters) {
            this(bindings, parameters, null);
        }

        void validateTypes(String graph, Map<String, Map<String, String>> columns) {
            if (weighted == null) return;
            WeightedShortestPathProcedure.weightType(bindings, weighted, columns);
            for (var endpoint : List.of(weighted.source(), weighted.target()))
                org.ontograph.exploration.ElementLookup.decode(graph, bindings, endpoint.elementId(), endpoint.label())
                        .key(bindings, columns);
        }
    }

    /** 过程与MATCH共用绑定检查作用域，过程只分析映射，不执行种子或邻接SQL。 */
    private AssetAnalysis analyze(String graph, Schema schema, String cypher, Map<String, Object> parameters,
                                  Long expectedVersion) {
        var syntax = CypherSyntax.parse(cypher);
        var call = syntax.statement().procedureQuery();
        if (LocalGraphProcedures.kind(call) != null) {
            var options = LocalGraphProcedures.parse(call, parameters, resultLimits.executionLimits());
            if (expectedVersion != null && options.mappingVersion() != expectedVersion)
                throw new IllegalArgumentException("局部分析options.mappingVersion与当前映射不同，请更新参数并核对口径");
            return new AssetAnalysis(LocalGraphProcedures.bindings(graph, schema, options), syntax.parameters());
        }
        if (call != null && WeightedShortestPathProcedure.matches(call)) {
            var options = WeightedShortestPathProcedure.parse(call, parameters,
                    resultLimits.maxListValues(), resultLimits.executionLimits());
            if (expectedVersion != null && options.mappingVersion() != expectedVersion)
                throw new IllegalArgumentException("加权路径options.mappingVersion与当前映射不同，请显式更新并核对口径");
            return new AssetAnalysis(WeightedShortestPathProcedure.bindings(graph, schema, options),
                    syntax.parameters(), options);
        }
        if (call != null) {
            var options = ReachabilityProcedure.parse(call, parameters, reachabilityLimits,
                    resultLimits.maxListValues(), resultLimits.executionLimits());
            if (expectedVersion != null && options.mappingVersion() != expectedVersion)
                throw new IllegalArgumentException("影响范围options.mappingVersion与当前映射不同，请显式更新参数并核对口径");
            return new AssetAnalysis(ReachabilityAssets.bindings(graph, schema, options), syntax.parameters());
        }
        var analysis = Compiler.analyzeParsed(schema, syntax, parameters, resultLimits.probeRows(),
                traversalLimits, shortestLimits, resultLimits.maxListValues());
        return new AssetAnalysis(analysis.bindings(), analysis.parameters());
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
                    properties, mapping.ids(), mapping.srcColumns(), mapping.dstColumns(),
                    mapping.catalog(), mapping.database()));
        });
        return result;
    }
}
