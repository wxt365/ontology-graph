package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataDocuments;

import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.DocumentStorage;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 工作台文档持久化兼容门面，负责跨查询资产、看板、修订和发布报告的协调。
 * 具体文档读写委托给分域存储；编解码由WorkbenchCodec负责，未发布草稿不会自动改变正式映射。
 */

/**
 * 草稿与看板各自具有独立 revision；原子保存不改变发布的 Schema。
 */
final class WorkbenchStore {
    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final DocumentKey directory = new DocumentKey(".workbench");
    private final Path lockDirectory;
    private final WorkbenchCodec codec;
    private final ReentrantLock processLock;
    private final MetadataDocuments documents;
    private final WorkbenchQueryStore queryStore;
    private final WorkbenchBoardStore boardStore;
    private final WorkbenchRevisionStore revisionStore;
    private final WorkbenchReviewStore reviewStore;

    WorkbenchStore(Path state, ObjectMapper json) throws IOException {
        this(state, json, null);
    }

    WorkbenchStore(Path state, ObjectMapper json, MetadataDatabase database) throws IOException {
        documents = new MetadataDocuments(state, database);
        lockDirectory = state.toAbsolutePath().normalize().resolve(".workbench");
        if (!documents.shared()) {
            documents.createDirectories(directory.child("drafts"));
            documents.createDirectories(directory.child("dashboards"));
        }
        this.codec = new WorkbenchCodec(json);
        processLock = !documents.shared()
                ? LOCKS.computeIfAbsent(lockDirectory.toRealPath(), key -> new ReentrantLock())
                : null;
        queryStore = new WorkbenchQueryStore(documents, codec, processLock, lockDirectory);
        boardStore = new WorkbenchBoardStore(documents, codec, processLock, lockDirectory);
        revisionStore = new WorkbenchRevisionStore(documents, codec, processLock, lockDirectory);
        reviewStore = new WorkbenchReviewStore(
                documents, codec, processLock, lockDirectory, queryStore, boardStore, revisionStore);
    }

    /**
     * 同一批正文可直接用于摘要列表或完整影响清单；允许扫描预算原样抛出SQLException。
     */
    interface ReviewedWrite<T> {
        T run() throws IOException, java.sql.SQLException;
    }

    <T> T coordinated(Collection<String> graphs, ReviewedWrite<T> action) throws IOException, java.sql.SQLException {
        return !documents.shared() ? action.run() : documents.transaction(graphs, action::run);
    }

    /**
     * 收集查询资产、看板和历史修订，形成有界的发布影响输入快照。
     */
    PublicationReview.Inventory inventory(String graph, long deadline)
            throws IOException, java.sql.SQLException {
        return reviewStore.inventory(graph, deadline);
    }

    PublicationReview.Result saveReview(
            String graph, PublicationReview.Report report, long deadline)
            throws IOException, java.sql.SQLException {
        return reviewStore.saveReview(graph, report, deadline);
    }

    PublicationReview.Result review(String graph, String publication, String id)
            throws IOException {
        return reviewStore.review(graph, publication, id);
    }

    <T> T reviewed(
            String graph,
            PublicationReview.Report report,
            ReviewedWrite<T> action)
            throws IOException, java.sql.SQLException {
        return reviewed(graph, report, () -> null, action);
    }

    <T> T reviewed(
            String graph,
            PublicationReview.Report report,
            ReviewedWrite<T> committed,
            ReviewedWrite<T> action)
            throws IOException, java.sql.SQLException {
        return reviewStore.reviewed(graph, report, committed::run, action::run);
    }

    String bindingDigest(QueryAssets.Validation validation) throws IOException {
        return reviewStore.bindingDigest(validation);
    }


    QueryAssets.Revision query(String graph, String id) throws IOException {
        return queryStore.query(graph, id);
    }

    QueryAssets.Revision query(String graph, String id, long revision) throws IOException {
        return queryStore.query(graph, id, revision);
    }

    QueryAssets.Page queries(String graph, String after, int limit) throws IOException {
        return queryStore.queries(graph, after, limit);
    }

    QueryAssets.History queryHistory(String graph, String id, Long before, int limit)
            throws IOException {
        return queryStore.queryHistory(graph, id, before, limit);
    }

    QueryAssets.Revision query(
            String graph,
            String id,
            long expected,
            QueryAssets.Content content,
            QueryAssets.Validation validation)
            throws IOException {
        return queryStore.query(graph, id, expected, content, validation);
    }

    QueryHistoryRecord querySnapshot(String key, String id) throws IOException {
        return queryStore.snapshot(directory.parent().child(key), id);
    }

    QueryHistoryRecord queryHistoryRecord(String graph, String id, long revision) throws IOException {
        return queryStore.historyRecord(graph, id, revision);
    }

    WorkbenchDocuments.ModelRevision captured(String graph, long draftRevision) throws IOException {
        return revisionStore.captured(graph, draftRevision);
    }

    /**
     * 每个冻结修订保留最近保存的报告；报告摘要与模型绑定，不能改用另一修订的检查结论。
     */
    <T> void report(String kind, String graph, String id, T report) throws IOException {
        reviewStore.report(kind, graph, id, report);
    }

    <T> T report(String kind, String graph, String id, Class<T> type) throws IOException {
        return reviewStore.report(kind, graph, id, type);
    }

    /**
     * 首次提交前冻结模型并保留恢复标识；重试同一标识时不能悄悄改用最新草稿。
     */
    WorkbenchDocuments.PublicationIntent prepare(String graph, String id, long draftRevision) throws IOException {
        return revisionStore.prepare(graph, id, draftRevision);
    }

    /**
     * 校验、预览和质量报告绑定冻结修订，不创建发布意向或切换映射。
     */
    WorkbenchDocuments.ModelRevision capture(String graph, long draftRevision) throws IOException {
        return revisionStore.capture(graph, draftRevision);
    }

    WorkbenchDocuments.ModelRevision model(String graph, String id) throws IOException {
        return revisionStore.model(graph, id);
    }

    WorkbenchDocuments.PublicationIntent intent(String graph, String id) throws IOException {
        return revisionStore.intent(graph, id);
    }

    Set<String> intents(String graph, String after, int limit) throws IOException {
        return revisionStore.intents(graph, after, limit);
    }

    static void checkModel(
            WorkbenchDocuments.PublicationIntent intent,
            WorkbenchDocuments.ModelRevision model)
            throws IOException {
        WorkbenchRevisionStore.checkModel(intent, model);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(String graph)
            throws IOException {
        return revisionStore.draft(graph);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph)
            throws IOException {
        return boardStore.dashboard(graph);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(
            String graph,
            long expected,
            WorkbenchDocuments.Draft content)
            throws IOException {
        return revisionStore.draft(graph, expected, content);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(
            String graph,
            long expected,
            WorkbenchDocuments.Dashboard content)
            throws IOException {
        return boardStore.dashboard(graph, expected, content);
    }

    record BoardSummary(String id, String title, long revision) {
    }

    record Boards(List<BoardSummary> items, String nextAfter) {
    }

    WorkbenchStore.Boards boards(String graph, String after, int limit) throws IOException {
        var page = boardStore.boards(graph, after, limit);
        return new Boards(
                page.items().stream()
                        .map(item -> new BoardSummary(item.id(), item.title(), item.revision()))
                        .toList(),
                page.nextAfter());
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(String graph, String id) throws IOException {
        return boardStore.board(graph, id);
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(
            String graph,
            String id,
            long expected,
            WorkbenchDocuments.Dashboard content)
            throws IOException {
        return boardStore.board(graph, id, expected, content);
    }

    private <T> WorkbenchDocuments.Document<T> readBytes(
            byte[] bytes,
            Class<T> type)
            throws IOException {
        return codec.document(bytes, type);
    }

    private DocumentKey file(String kind, String graph) {
        MappingStore.validateGraph(graph);
        return directory.child(kind).child(graph + ".json");
    }

    Set<String> names(String after, int limit) throws IOException {
        return new TreeSet<>(documents.graphNames(DocumentStorage.GraphListing.WORKBENCH, after, limit));
    }

    record GraphState(long draftRevision, Long draftBaseVersion, long dashboardRevision) {
    }

    /**
     * 一批最多四张图的八份1 MiB文档；只保留列表字段，不保留整页草稿正文。
     */
    Map<String, GraphState> graphStates(Collection<String> graphs) throws IOException {
        var names = new ArrayList<>(new LinkedHashSet<>(graphs));
        var states = new LinkedHashMap<String, GraphState>();
        for (int offset = 0; offset < names.size(); offset += 4) {
            var selected = names.subList(offset, Math.min(offset + 4, names.size()));
            var paths = new ArrayList<DocumentKey>();
            for (String name : selected) {
                paths.add(file("drafts", name));
                paths.add(file("dashboards", name));
            }
            var encoded = documents.readBatch(paths, WORKBENCH_DOCUMENT_BYTES);
            for (int index = 0; index < selected.size(); index++) {
                var draft = readBytes(encoded.get(paths.get(index * 2)), WorkbenchDocuments.Draft.class);
                var board = readBytes(encoded.get(paths.get(index * 2 + 1)), WorkbenchDocuments.Dashboard.class);
                states.put(
                        selected.get(index),
                        new GraphState(
                                draft == null ? 0 : draft.revision(),
                                draft == null ? null : draft.content().baseVersion(),
                                board == null ? 0 : board.revision()));
            }
        }
        return Collections.unmodifiableMap(states);
    }

    /**
     * 迁移逐份使用原读取器校验摘要和身份，不通过重新保存来改变ID、修订或JSON字节。
     */
    void validateSnapshotDocument(String key, MappingStore mappings) throws IOException {
        WorkbenchMigrationValidator.validate(key, this, mappings);
    }

}
