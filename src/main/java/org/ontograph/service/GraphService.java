package org.ontograph.service;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import org.ontograph.api.vo.response.QualityCheckResponse;
import org.ontograph.api.vo.response.SchemaVersionsResponse;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.ReachabilityLimits;
import org.ontograph.executor.analysis.LocalAnalysisLimits;
import org.ontograph.executor.frontier.WeightedShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.exploration.NeighborExpansion;
import org.ontograph.metadata.DorisCatalog;
import org.ontograph.metadata.SourcePolicy;
import org.ontograph.metadata.SourceAccess;
import org.ontograph.metadata.SourceFailure;
import org.ontograph.metadata.SourceGuard;
import org.ontograph.metadata.SourceDirectory;
import org.ontograph.metadata.SourceRef;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.observability.MetadataMetrics.Operation;
import org.ontograph.quality.DataQuality;
import org.ontograph.workbench.DraftInspection;
import org.ontograph.workbench.PublicationReview;
import org.ontograph.workbench.QueryAssets;
import org.ontograph.workbench.WorkbenchDocuments;

/**
 * 图服务的协议无关门面，保持HTTP/Bolt共用的公开方法和响应记录。
 * <p>发布、质量、探索和绑定分析分别交给包内服务，所有领域复用同一存储、并发额度和执行作用域。
 * 已发布映射是查询依据，工作台未发布草稿不会自动生效。
 */
@Service
@EnableConfigurationProperties({ TraversalLimits.class, ShortestPathLimits.class, ReachabilityLimits.class,
        WeightedShortestPathLimits.class, LocalAnalysisLimits.class, QueryResultLimits.class, QueryAdmissionLimits.class })
public class GraphService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(GraphService.class);
    private org.ontograph.analysis.AnalysisProcedures analysisProcedures;

    /** 异步作业的独立资源作用域，不让状态/取消等待在线查询许可。 */
    @Autowired(required = false)
    void analysisProcedures(org.ontograph.analysis.AnalysisProcedures procedures) { this.analysisProcedures = procedures; }

    private volatile SourcePolicy sources = SourcePolicy.SINGLE;
    private SourceGuard guard;

    @Autowired(required = false)
    void sources(SourceGuard guard) {
        this.guard = guard;
        this.sources = guard.policy();
        exploration.access(this::requireReadable);
    }

    /** 源位置的写入门槛也覆盖尚未投影成技术标签的逻辑元素。 */
    public void checkDraft(WorkbenchDocuments.Draft draft) {
        WorkbenchDocuments.validate(draft);
        if (sources.multiDatabaseEnabled()) guard.requireFloor();
        requireReadable(draft.accessSchema());
    }

    private void checkWrite(Schema schema) {
        if (guard == null) sources.check(schema);
        else guard.write(schema);
    }

    /** 已保存详情不能依赖旧的授权结论。单库部署核对启动时绑定的来源范围。 */
    public void requireReadable(Schema schema) {
        sources.check(schema);
        if (!sources.multiDatabaseEnabled()) return;
        try {
            metadataExecution.runSql(Operation.SOURCE_ACCESS, connection -> {
                SourceAccess.verify(connection, schema, sources);
                return null;
            });
        } catch (SQLException error) {
            throw SourceFailure.unavailable(error);
        }
    }

    private void verifyCandidate(Schema schema) throws SQLException {
        if (!sources.multiDatabaseEnabled()) return;
        try {
            metadataExecution.runSql(Operation.SOURCE_ACCESS, db -> {
                SourceAccess.verify(db, schema, sources);
                return null;
            });
        } catch (SQLException error) {
            if (SourceFailure.denied(error)) throw SourceFailure.denied();
            if (!SourceAccess.schemaError(error)) throw error;
            // 缺表或缺列时仅用结构校验定位字段。即使结构刚好恢复，也不能跳过失败的授权检查。
            metadataExecution.runSql(Operation.SOURCE_ACCESS, db -> {
                MappingStore.validateColumns(schema, db, new java.util.HashMap<>(),
                        System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5), null);
                return null;
            });
            throw error;
        }
    }

    private PublishedSchema readable(PublishedSchema published) {
        requireReadable(published.schema());
        return published;
    }

    private final MappingStore mappings;
    private final DataSource healthDataSource;
    private final DorisQueryExecution execution;
    private final DorisMetadataExecution metadataExecution;
    private final GraphPublicationService publications;
    private final GraphQualityService quality;
    private final GraphExplorationService exploration;
    private final QueryBindingInspectionService bindings;

    GraphService(ObjectMapper json, Path state, DataSource dataSource,
            int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage,
            InstanceIdentity identity) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits,
                resultLimits, storage, identity, QueryAdmissionLimits.IMMEDIATE);
    }

    GraphService(ObjectMapper json, @Value("${graph.state-dir}") Path state, DataSource dataSource,
            @Value("${graph.max-concurrent-queries:8}") int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits, resultLimits,
                storage, identity, admissionLimits, ReachabilityLimits.DEFAULT);
    }

    @Autowired
    public GraphService(ObjectMapper json, @Value("${graph.state-dir}") Path state, DataSource dataSource,
            @Value("${graph.max-concurrent-queries:8}") int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits,
            ReachabilityLimits reachabilityLimits, WeightedShortestPathLimits weightedLimits,
            LocalAnalysisLimits analysisLimits, DorisHealthConnections healthConnections) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits, resultLimits,
                storage, identity, admissionLimits, reachabilityLimits, weightedLimits, healthConnections.source(), analysisLimits);
    }

    /** 保留测试和嵌入式装配的旧构造器；Spring实际使用上方显式装配算法预算的构造器。 */
    GraphService(ObjectMapper json, Path state, DataSource dataSource, int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits,
            ReachabilityLimits reachabilityLimits, DorisHealthConnections healthConnections) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits, resultLimits,
                storage, identity, admissionLimits, reachabilityLimits, WeightedShortestPathLimits.DEFAULT,
                healthConnections.source());
    }

    GraphService(ObjectMapper json, Path state, DataSource dataSource,
            int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits,
            ReachabilityLimits reachabilityLimits) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits, resultLimits,
                storage, identity, admissionLimits, reachabilityLimits, WeightedShortestPathLimits.DEFAULT, dataSource);
    }

    private GraphService(ObjectMapper json, Path state, DataSource dataSource,
            int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits,
            ReachabilityLimits reachabilityLimits, WeightedShortestPathLimits weightedLimits,
            DataSource healthDataSource) throws IOException {
        this(json, state, dataSource, maxConcurrentQueries, metrics, traversalLimits, shortestLimits, resultLimits,
                storage, identity, admissionLimits, reachabilityLimits, weightedLimits, healthDataSource, LocalAnalysisLimits.DEFAULT);
    }

    private GraphService(ObjectMapper json, Path state, DataSource dataSource,
            int maxConcurrentQueries, QueryMetrics metrics,
            TraversalLimits traversalLimits, ShortestPathLimits shortestLimits, QueryResultLimits resultLimits,
            MetadataStorage storage, InstanceIdentity identity, QueryAdmissionLimits admissionLimits,
            ReachabilityLimits reachabilityLimits, WeightedShortestPathLimits weightedLimits,
            DataSource healthDataSource, LocalAnalysisLimits analysisLimits) throws IOException {
        if (maxConcurrentQueries < 1 || maxConcurrentQueries > 1024)
            throw new IllegalArgumentException("graph.max-concurrent-queries 必须在 1 到 1024 之间");
        this.healthDataSource = healthDataSource;
        // 所有领域共用一个额度，不能把连接池上限当成整个请求的并发上限。
        var querySlots = new QueryAdmission(new Semaphore(maxConcurrentQueries, true), admissionLimits);
        execution = new DorisQueryExecution(dataSource, querySlots, metrics, traversalLimits, shortestLimits, resultLimits,
                identity == null ? null : identity.id(), reachabilityLimits, weightedLimits, analysisLimits);
        metadataExecution = new DorisMetadataExecution(dataSource, querySlots, metrics.metadata());
        mappings = new MappingStore(state, json, storage == null ? null : storage.database());
        publications = new GraphPublicationService(mappings, metadataExecution);
        quality = new GraphQualityService(metadataExecution, execution);
        exploration = new GraphExplorationService(mappings, execution, shortestLimits);
        bindings = new QueryBindingInspectionService(dataSource, querySlots, metadataExecution, traversalLimits,
                shortestLimits, resultLimits, reachabilityLimits);
    }

    public @PostConstruct void verifyDoris() throws SQLException {
        // Doris 使用 MySQL 协议。通过服务端版本注释识别 Doris，并确认会话已选库。
        long started = System.nanoTime();
        String stage = "ACQUIRE";
        try (var db = healthDataSource.getConnection()) {
            stage = "IDENTITY";
            try (var stmt = db.createStatement()) {
                stmt.setQueryTimeout(5);
                try (var rows = stmt.executeQuery("SELECT @@version_comment, DATABASE()")) {
                    if (!rows.next())
                        throw new IllegalArgumentException("Doris 身份校验没有返回结果");
                    String version = rows.getString(1);
                    String database = rows.getString(2);
                    if (version == null || !version.toLowerCase(Locale.ROOT).contains("doris") || database == null
                            || database.isBlank())
                        throw new IllegalArgumentException("GRAPH_JDBC_URL 必须指向一个已选库的 Apache Doris 实例");
                    if (guard != null) sources = guard.bind(database);
                }
            }
            stage = "RELEASE";
        } catch (SQLException | RuntimeException error) {
            logDorisHealthFailure(stage, started, error);
            throw error;
        }
    }

    private void logDorisHealthFailure(String stage, long started, Exception error) {
        // 只记录白名单诊断字段；JDBC异常正文/堆栈可能带地址、账号及连接参数。
        String sqlState = error instanceof SQLException sql ? sql.getSQLState() : null;
        if (sqlState == null || !sqlState.matches("[A-Z0-9]{5}")) sqlState = "UNKNOWN";
        int active = -1, idle = -1, pending = -1;
        try {
            if (healthDataSource instanceof com.zaxxer.hikari.HikariDataSource source && source.getHikariPoolMXBean() != null) {
                var pool = source.getHikariPoolMXBean();
                active = pool.getActiveConnections();
                idle = pool.getIdleConnections();
                pending = pool.getThreadsAwaitingConnection();
            }
        } catch (RuntimeException ignored) {
            // 诊断自身失败不能覆盖原健康异常；-1表示未知，不冒充空闲。
            active = idle = pending = -1;
        }
        LOG.warn("Doris健康校验失败 stage={} type={} sqlState={} elapsedMs={} poolActive={} poolIdle={} poolPending={}",
                stage, error.getClass().getSimpleName(), sqlState, (System.nanoTime() - started) / 1000000,
                active, idle, pending);
    }

    /** graph 仅供元素身份隔离使用，不改变映射发布和读取接口的 JSON 合同。 */
    public record PublishedSchema(long version, Schema schema, @JsonIgnore String graph) {
        public PublishedSchema(long version, Schema schema) {
            this(version, schema, "default");
        }
    }

    /** rows与columns逐列对应；truncated表示服务行数上限截断，不表示画布自身的显示裁剪。 */
    public record Result(long version, List<String> columns, List<List<Object>> rows, boolean truncated) {
    }

    public PublishedSchema publish(String graph, Schema schema) throws IOException, SQLException {
        return publish(graph, schema, null);
    }

    /** expectedVersion=0 表示仅允许首次创建；REST 入口要求提供版本前提。 */
    public PublishedSchema publish(String graph, Schema schema, Long expectedVersion) throws IOException, SQLException {
        Schema.validate(schema);
        checkWrite(schema);
        mappings.checkExpected(graph, expectedVersion);
        verifyCandidate(schema);
        return publications.publish(graph, schema, expectedVersion);
    }

    /** 工作台按不可变模型发布；成功请求的重试不访问 Doris，也不占查询额度。 */
    public PublishedSchema publishModel(String graph, Schema schema, SchemaPublication publication)
            throws IOException, SQLException {
        return publishModel(graph, schema, publication, null);
    }

    public PublishedSchema publishModel(String graph, Schema schema, SchemaPublication publication,
            WorkbenchDocuments.Editor editor) throws IOException, SQLException {
        return publishModel(graph, schema, publication, editor, null);
    }

    public PublishedSchema publishModel(String graph, Schema schema, SchemaPublication publication,
            WorkbenchDocuments.Editor editor, Map<String, Map<String, String>> expectedColumns)
            throws IOException, SQLException {
        checkWrite(schema);
        verifyCandidate(schema);
        return publications.publishModel(graph, schema, publication, editor, expectedColumns);
    }

    public SchemaPublication.Result publication(String graph, String id) throws IOException {
        return publications.publication(graph, id);
    }

    public boolean sharedMetadata() {
        return mappings.shared();
    }

    @FunctionalInterface
    public interface PreparedPublication {
        PublishedSchema commit() throws IOException, SQLException;
    }

    /** 工作台先完成Doris校验，再持有图锁重核资产依赖并提交，避免跨库长事务。 */
    public PreparedPublication preparePublication(String graph, Schema schema, SchemaPublication publication,
            WorkbenchDocuments.Editor editor, Map<String, Map<String, String>> expectedColumns)
            throws IOException, SQLException {
        checkWrite(schema);
        verifyCandidate(schema);
        return publications.preparePublication(graph, schema, publication, editor, expectedColumns);
    }

    public SchemaPublication publicationAtVersion(String graph, long version) throws IOException {
        return publications.publicationAtVersion(graph, version);
    }

    /** 结构检查先于Doris访问，检查结果仍绑定调用方传入的草稿。 */
    public DraftInspection.Report inspectDraft(WorkbenchDocuments.Draft draft) throws SQLException {
        checkDraft(draft);
        return quality.inspectDraft(draft);
    }

    /** 未发布预览使用独立身份作用域，不发布模型。 */
    public Result preview(String graph, WorkbenchDocuments.ModelRevision model, DataQuality.Target target, String label,
            int limit) throws SQLException {
        checkDraft(model.content());
        return quality.preview(graph, model, target, label, limit);
    }

    public DataQuality.Report draftQuality(WorkbenchDocuments.Draft draft, DataQuality.Options options)
            throws SQLException {
        checkDraft(draft);
        return quality.draftQuality(draft, options);
    }

    public Optional<PublishedSchema> schema(String graph) throws IOException {
        return Optional.ofNullable(mappings.current(graph))
                .map(published -> readable(new PublishedSchema(published.version(), published.schema(), graph)));
    }

    public java.util.Set<String> publishedNames(String after, int limit) throws IOException {
        return mappings.names(after, limit);
    }

    /** 图列表批量汇总版本，沿用映射正文校验，不借用Doris连接。 */
    public Map<String, Long> publishedVersions(java.util.Collection<String> graphs) throws IOException {
        return mappings.currentVersions(graphs);
    }

    public boolean multiDatabaseEnabled() {
        return sources.multiDatabaseEnabled();
    }

    public SourceDirectory.Page<SourceDirectory.Name> catalogs(String search, int limit, String cursor)
            throws SQLException {
        return metadataExecution.runSql(Operation.CATALOG_TABLES,
                db -> new SourceDirectory(sources, db).catalogs(search, limit, cursor));
    }

    public SourceDirectory.Page<SourceDirectory.Name> databases(String catalog, String search, int limit,
                                                                String cursor) throws SQLException {
        return metadataExecution.runSql(Operation.CATALOG_TABLES,
                db -> new SourceDirectory(sources, db).databases(catalog, search, limit, cursor));
    }

    public SourceDirectory.Page<DorisCatalog.Table> catalogTables(String catalog, String database, String search,
                                                                 int limit, String cursor) throws SQLException {
        DorisCatalog.validateSearch(search, limit);
        sources.check(catalog, database);
        return metadataExecution.runSql(Operation.CATALOG_TABLES,
                db -> new SourceDirectory(sources, db).tables(catalog, database, search, limit, cursor));
    }

    public List<DorisCatalog.Column> catalogColumns(String catalog, String database, String table) throws SQLException {
        var ref = new SourceRef(catalog, database, table);
        sources.check(catalog, database);
        return metadataExecution.runSql(Operation.CATALOG_COLUMNS,
                db -> new SourceDirectory(sources, db).columns(ref));
    }

    public PublishedSchema schemaVersion(String graph, long version) throws IOException {
        return readable(publications.schemaVersion(graph, version));
    }

    /** 历史读取不访问 Doris；展示历史不等于该版本仍可通过当前源表校验。 */
    public SchemaVersionsResponse schemaVersions(String graph, Long beforeVersion, int limit) throws IOException {
        return publications.schemaVersions(graph, beforeVersion, limit);
    }

    /** 回滚是用历史内容发布一个新版本；版本号继续递增，不能直接把当前指针降回旧版本。 */
    public PublishedSchema rollback(String graph, long version, long expectedVersion) throws IOException, SQLException {
        var target = publications.schemaVersion(graph, version);
        checkWrite(target.schema());
        verifyCandidate(target.schema());
        return publications.rollback(graph, version, expectedVersion);
    }

    public QualityCheckResponse checkQuality(PublishedSchema published, DataQuality.Options options)
            throws SQLException {
        sources.check(published.schema());
        return quality.checkQuality(published, options);
    }

    public QualityCheckResponse checkQuality(PublishedSchema published, DataQuality.Options options,
            QueryCancellation cancellation) throws SQLException {
        sources.check(published.schema());
        return quality.checkQuality(published, options, cancellation);
    }

    public Result query(PublishedSchema published, String cypher, Map<String, Object> parameters) throws SQLException {
        return query(published, cypher, parameters, new QueryCancellation());
    }

    /** 图版本、稳定元素身份与游标检查由探索服务统一准备。 */
    public Result lookupVertex(String graph, long version, String elementId, String label,
            QueryCancellation cancellation) throws IOException, SQLException {
        return exploration.lookupVertex(graph, version, elementId, label, cancellation);
    }

    public NeighborExpansion.Page neighbors(String graph, long version, String elementId, String label,
            NeighborExpansion.Direction direction, List<String> types, int limit, String cursor,
            QueryCancellation cancellation) throws IOException, SQLException {
        return exploration.neighbors(graph, version, elementId, label, direction, types, limit, cursor, cancellation);
    }

    public Result explorePath(String graph, long version, String startId, String startLabel, String finishId,
            String finishLabel, NeighborExpansion.Direction direction, List<String> types, int maxHops,
            QueryCancellation cancellation) throws IOException, SQLException {
        return exploration.explorePath(graph, version, startId, startLabel, finishId, finishLabel, direction, types,
                maxHops, cancellation);
    }

    /** 外部协议持有取消上下文，在 RESET、断连或停机时终止同一请求。 */
    public Result query(PublishedSchema published, String cypher, Map<String, Object> parameters,
            QueryCancellation cancellation) throws SQLException {
        return query(published, cypher, parameters, cancellation, "anonymous-loopback");
    }

    public Result query(PublishedSchema published, String cypher, Map<String, Object> parameters,
                        QueryCancellation cancellation, String subject) throws SQLException {
        sources.check(published.schema());
        if (analysisProcedures != null && org.ontograph.analysis.AnalysisProcedures.matches(cypher))
            return analysisProcedures.execute(published, cypher, parameters, cancellation, subject);
        return execution.query(published, cypher, parameters, cancellation, null);
    }

    /** 一份报告内共享源端元数据，不跨请求缓存。 */
    public PublicationReview.Analysis reviewModel(WorkbenchDocuments.Draft candidate, PublishedSchema current,
            List<PublicationReview.Inspection> queries, long deadline) throws SQLException {
        checkDraft(candidate);
        if (current != null) sources.check(current.schema());
        return bindings.reviewModel(candidate, current, queries, deadline);
    }

    public QueryAssets.Validation validateAsset(PublishedSchema published, QueryAssets.Content content,
            Map<String, Object> parameters) throws SQLException {
        sources.check(published.schema());
        return bindings.validateAsset(published, content, parameters);
    }

    public QueryAssets.Validation validateAsset(PublishedSchema published, QueryAssets.Content content,
            Map<String, Object> parameters, QueryCancellation cancellation) throws SQLException {
        sources.check(published.schema());
        return bindings.validateAsset(published, content, parameters, cancellation);
    }

}
