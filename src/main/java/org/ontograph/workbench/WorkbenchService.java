package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.quality.DataQuality;
import org.ontograph.service.GraphService;

/**
 * 工作台公开门面；按业务职责委派，所有服务共用同一存储及Doris执行入口。
 */
@Service
public class WorkbenchService {
    private final WorkbenchStore store;
    private final GraphService graphs;
    private final QueryAssetService queries;
    private final DashboardService dashboards;
    private final ModelPublicationService publications;
    private final DraftReviewService reviews;

    public record Graph(String graph, long publishedVersion, long draftRevision, Long draftBaseVersion,
                        long dashboardRevision) {
    }

    public record Page(List<Graph> items, String nextAfter) {
    }

    public record Publications(List<SchemaPublication.Result> items, String nextAfter) {
    }

    public record VersionModel(long version, String modelRevision, WorkbenchDocuments.Draft content) {
    }

    public record DraftValidation(long draftRevision, String modelRevision, long baseVersion,
                                  DraftInspection.Report report) {
    }

    public record DraftPreview(long draftRevision, String modelRevision, long baseVersion, DataQuality.Target target,
                               String label,
                               int limit, Schema.Mapping mapping, List<String> columns, List<List<Object>> rows,
                               boolean truncated) {
    }

    public record DraftQuality(long draftRevision, String modelRevision, long baseVersion, String checkedAt,
                               DataQuality.Options options, DataQuality.Report report) {
    }

    public record DraftReviews(long draftRevision, String modelRevision, DraftValidation validation,
                               DraftQuality quality) {
    }

    WorkbenchService(Path state, ObjectMapper json, GraphService graphs) throws IOException {
        this(state, json, graphs, null);
    }

    @Autowired
    WorkbenchService(@Value("${graph.state-dir}") Path state, ObjectMapper json, GraphService graphs, MetadataStorage storage) throws IOException {
        store = new WorkbenchStore(state, json, storage == null ? null : storage.database());
        this.graphs = graphs;
        var assetJson = QueryAssets.mapper(json);
        queries = new QueryAssetService(store, graphs, assetJson);
        dashboards = new DashboardService(store, queries, assetJson);
        publications = new ModelPublicationService(store, graphs, assetJson);
        reviews = new DraftReviewService(store, graphs);
    }

    /**
     * 图名称游标分页；批量读取汇总所需文档，各revision仍是观察值，不代表跨文档事务快照。
     */
    public Page graphs(String after, int limit) throws IOException {
        if (after != null) MappingStore.validateGraph(after);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        var names = new TreeSet<>(graphs.publishedNames(after, limit + 1));
        names.addAll(store.names(after, limit + 1));
        while (names.size() > limit + 1) names.pollLast();
        boolean more = names.size() > limit;
        if (more) names.pollLast();
        var values = new ArrayList<Graph>();
        var versions = graphs.publishedVersions(names);
        var states = store.graphStates(names);
        for (String name : names) {
            var state = states.get(name);
            values.add(new Graph(name, versions.getOrDefault(name, 0L), state.draftRevision(), state.draftBaseVersion(), state.dashboardRevision()));
        }
        return new Page(List.copyOf(values), more ? names.last() : null);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(String graph) throws IOException {
        var document = store.draft(graph);
        if (document != null) graphs.checkDraft(document.content());
        return document;
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(String graph, long expected, WorkbenchDocuments.Draft content) throws IOException {
        graphs.checkDraft(content);
        return store.draft(graph, expected, content);
    }

    /**
     * 查询资产保持固定修订，检查与执行委派到同一资产服务。
     */
    public QueryAssets.Page queries(String graph, String after, int limit) throws IOException {
        return queries.queries(graph, after, limit);
    }

    public QueryAssets.Revision queryAsset(String graph, String id, Long revision) throws IOException {
        return queries.queryAsset(graph, id, revision);
    }

    public QueryAssets.History queryHistory(String graph, String id, Long before, int limit) throws IOException {
        return queries.queryHistory(graph, id, before, limit);
    }

    public QueryAssets.Revision saveQuery(String graph, String id, long expected, long mappingVersion, QueryAssets.Content content) throws IOException, SQLException {
        return queries.saveQuery(graph, id, expected, mappingVersion, content);
    }

    public QueryAssets.Inspection inspectQuery(String graph, String id, long revision, long version, String parameters) throws IOException, SQLException {
        return queries.inspectQuery(graph, id, revision, version, parameters);
    }

    public GraphService.Result executeQuery(String graph, String id, long revision, long version, String parameters, String acceptedBinding) throws IOException, SQLException {
        return queries.executeQuery(graph, id, revision, version, parameters, acceptedBinding);
    }

    public GraphService.Result executeQuery(String graph, String id, long revision, long version, String parameters, String acceptedBinding, QueryCancellation cancellation) throws IOException, SQLException {
        return queries.executeQuery(graph, id, revision, version, parameters, acceptedBinding, cancellation);
    }

    /**
     * 默认看板别名与多看板继续使用各自revision，口径确认不由普通保存伪造。
     */
    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph) throws IOException {
        return dashboards.dashboard(graph);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph, long expected, WorkbenchDocuments.Dashboard content) throws IOException {
        return dashboards.dashboard(graph, expected, content);
    }

    public DashboardBindings.Boards boards(String graph, String after, int limit) throws IOException {
        return dashboards.boards(graph, after, limit);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(String graph, String id) throws IOException {
        return dashboards.board(graph, id);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(String graph, String id, long expected, WorkbenchDocuments.Dashboard content) throws IOException {
        return dashboards.board(graph, id, expected, content);
    }

    public DashboardBindings.Inspection inspectCard(String graph, String board, String cardId, String overrides) throws IOException, SQLException {
        return dashboards.inspectCard(graph, board, cardId, overrides);
    }

    public DashboardBindings.Inspection inspectCard(String graph, String board, String cardId, String overrides, Long expected) throws IOException, SQLException {
        return dashboards.inspectCard(graph, board, cardId, overrides, expected);
    }

    public GraphService.Result executeCard(String graph, String board, String cardId, long expected, String overrides) throws IOException, SQLException {
        return dashboards.executeCard(graph, board, cardId, expected, overrides);
    }

    public GraphService.Result executeCard(String graph, String board, String cardId, long expected, String overrides, QueryCancellation cancellation) throws IOException, SQLException {
        return dashboards.executeCard(graph, board, cardId, expected, overrides, cancellation);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> confirmCard(String graph, String board, String cardId, long expected, long version, String digest, String overrides) throws IOException, SQLException {
        return dashboards.confirmCard(graph, board, cardId, expected, version, digest, overrides);
    }

    public DashboardBindings.Upgrade previewUpgrade(String graph, String board, String cardId, long expected, long revision, String parameters) throws IOException, SQLException {
        return dashboards.previewUpgrade(graph, board, cardId, expected, revision, parameters);
    }

    public GraphService.Result trialUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest) throws IOException, SQLException {
        return dashboards.trialUpgrade(graph, board, cardId, expected, revision, version, parameters, digest);
    }

    public GraphService.Result trialUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest, QueryCancellation cancellation) throws IOException, SQLException {
        return dashboards.trialUpgrade(graph, board, cardId, expected, revision, version, parameters, digest, cancellation);
    }

    public WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> adoptUpgrade(String graph, String board, String cardId, long expected, long revision, long version, String parameters, String digest) throws IOException, SQLException {
        return dashboards.adoptUpgrade(graph, board, cardId, expected, revision, version, parameters, digest);
    }

    /**
     * 原发布标识、冻结模型和提交证据在同一发布服务中核验。
     */
    public WorkbenchDocuments.PublicationIntent prepare(String graph, String id, long draftRevision) throws IOException {
        var document = store.draft(graph);
        if (document != null) graphs.checkDraft(document.content());
        return publications.prepare(graph, id, draftRevision);
    }

    public WorkbenchDocuments.ModelRevision model(String graph, String id) throws IOException {
        var model = publications.model(graph, id);
        if (model != null) graphs.checkDraft(model.content());
        return model;
    }

    public SchemaPublication.Result publication(String graph, String id) throws IOException {
        return publications.publication(graph, id);
    }

    public SchemaPublication.Result publish(String graph, String id, String modelRevision) throws IOException, SQLException {
        return publications.publish(graph, id, modelRevision);
    }

    public SchemaPublication.Result publish(String graph, String id, String modelRevision, String reviewDigest, boolean acknowledgeImpact) throws IOException, SQLException {
        return publications.publish(graph, id, modelRevision, reviewDigest, acknowledgeImpact);
    }

    public PublicationReview.Result reviewPublication(String graph, String id, String modelRevision) throws IOException, SQLException {
        return publications.reviewPublication(graph, id, modelRevision);
    }

    public PublicationReview.Result publicationReview(String graph, String id, String digest) throws IOException {
        var review = publications.publicationReview(graph, id, digest);
        if (review != null) {
            var report = review.report();
            model(graph, report.modelRevision());
            if (report.currentVersion() > 0) graphs.schemaVersion(graph, report.currentVersion());
            if (report.expectedVersion() > 0 && report.expectedVersion() != report.currentVersion())
                graphs.schemaVersion(graph, report.expectedVersion());
        }
        return review;
    }

    /**
     * 检查结果只关联所捕获的模型；保存草稿不会隐式发布。
     */
    public DraftValidation validateDraft(String graph, long revision) throws IOException, SQLException {
        return reviews.validateDraft(graph, revision);
    }

    public DraftPreview previewDraft(String graph, long revision, DataQuality.Target target, String label, int limit) throws IOException, SQLException {
        return reviews.previewDraft(graph, revision, target, label, limit);
    }

    public DraftQuality qualityDraft(String graph, long revision, DataQuality.Options options) throws IOException, SQLException {
        return reviews.qualityDraft(graph, revision, options);
    }

    public DraftReviews draftReviews(String graph, long revision) throws IOException {
        var result = reviews.draftReviews(graph, revision);
        if (result != null && result.modelRevision() != null) model(graph, result.modelRevision());
        return result;
    }

    public DraftReviews modelReviews(String graph, String id) throws IOException {
        model(graph, id);
        return reviews.modelReviews(graph, id);
    }

    public Publications publications(String graph, String after, int limit) throws IOException {
        return publications.publications(graph, after, limit);
    }

    public VersionModel versionModel(String graph, long version) throws IOException {
        return publications.versionModel(graph, version);
    }

    public ModelComparison.Result compareVersions(String graph, long before, long after) throws IOException {
        return publications.compareVersions(graph, before, after);
    }
}
