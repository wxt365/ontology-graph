package org.ontograph.workbench;

import static org.ontograph.metadata.MetadataFailure.Reason.STORE_BUSY;
import static org.ontograph.metadata.MetadataFailure.Reason.VERSION_CONFLICT;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.DocumentStorage;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.MetadataFileLock;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 工作台检查报告和发布影响报告的存储边界。
 *
 * <p>影响扫描、报告摘要和发布提交继续共享同一工作台锁；报告保存前重新扫描资产，
 * 发布提交时再次核对摘要，避免报告与看板或查询修订之间出现间隙。
 */
final class WorkbenchReviewStore {
    private static final DocumentKey DIRECTORY = new DocumentKey(".workbench");

    private final MetadataDocuments documents;
    private final WorkbenchCodec codec;
    private final ReentrantLock processLock;
    private final Path lockDirectory;
    private final WorkbenchQueryStore queries;
    private final WorkbenchBoardStore boards;
    private final WorkbenchRevisionStore revisions;

    WorkbenchReviewStore(
            MetadataDocuments documents,
            WorkbenchCodec codec,
            ReentrantLock processLock,
            Path lockDirectory,
            WorkbenchQueryStore queries,
            WorkbenchBoardStore boards,
            WorkbenchRevisionStore revisions) {
        this.documents = documents;
        this.codec = codec;
        this.processLock = processLock;
        this.lockDirectory = lockDirectory;
        this.queries = queries;
        this.boards = boards;
        this.revisions = revisions;
    }

    @FunctionalInterface
    interface ReviewedWrite<T> {
        T run() throws IOException, java.sql.SQLException;
    }

    PublicationReview.Inventory inventory(String graph, long deadline)
            throws IOException, java.sql.SQLException {
        MappingStore.validateGraph(graph);
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transaction(Set.of(graph), () -> inventory(graph, deadline));
        }
        try (var ignored = lock()) {
            return inventoryLocked(graph, deadline);
        }
    }

    PublicationReview.Result saveReview(
            String graph,
            PublicationReview.Report report,
            long deadline)
            throws IOException, java.sql.SQLException {
        String id = codec.digest(report);
        DocumentKey path = reviewFile(graph, report.publicationId(), id);
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transaction(
                    Set.of(graph),
                    () -> saveReview(graph, report, deadline));
        }
        try (var ignored = lock()) {
            if (!inventoryLocked(graph, deadline).digest().equals(report.inventoryDigest())) {
                throw conflict("查询资产或看板已变化，请重新生成发布影响报告");
            }
            directories(path.parent());
            documents.write(path, codec.review(id, report));
            return new PublicationReview.Result(id, report);
        }
    }

    PublicationReview.Result review(String graph, String publication, String id)
            throws IOException {
        return codec.review(
                documents.read(reviewFile(graph, publication, id), DOCUMENT_BYTES),
                publication,
                id);
    }

    <T> T reviewed(
            String graph,
            PublicationReview.Report report,
            ReviewedWrite<T> committed,
            ReviewedWrite<T> action)
            throws IOException, java.sql.SQLException {
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transaction(
                    Set.of(graph),
                    () -> reviewed(graph, report, committed, action));
        }
        try (var ignored = lock()) {
            // 并发重试等待图锁后，优先返回已经提交的原发布，不受后续资产变化影响。
            T existing = committed.run();
            if (existing != null) {
                return existing;
            }
            if (!inventoryLocked(
                    graph,
                    System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30))
                    .digest()
                    .equals(report.inventoryDigest())) {
                throw conflict("查询资产或看板已变化，请重新生成发布影响报告");
            }
            // 写锁覆盖映射提交，资产保存不能插入“检查摘要”与“映射生效”之间。
            return action.run();
        }
    }

    String bindingDigest(QueryAssets.Validation validation) throws IOException {
        return codec.digest(validation);
    }

    <T> void report(String kind, String graph, String id, T report) throws IOException {
        if (report == null) {
            throw new IllegalArgumentException("检查报告不能为空");
        }
        DocumentKey path = reportFile(kind, graph, id);
        if (documents.shared() && !documents.inTransaction()) {
            documents.transactionIo(Set.of(graph), () -> {
                report(kind, graph, id, report);
                return null;
            });
            return;
        }
        try (var ignored = lock()) {
            if (revisions.model(graph, id) == null) {
                throw new IOException("检查报告关联的模型修订缺失");
            }
            directories(path.parent());
            documents.write(path, codec.report(id, report));
        }
    }

    <T> T report(String kind, String graph, String id, Class<T> type) throws IOException {
        byte[] bytes = documents.read(reportFile(kind, graph, id), DOCUMENT_BYTES);
        if (bytes == null) {
            return null;
        }
        T value = codec.report(bytes, id, type);
        if (revisions.model(graph, id) == null) {
            throw new IOException("检查报告关联的模型修订缺失");
        }
        return value;
    }

    private PublicationReview.Inventory inventoryLocked(String graph, long deadline)
            throws IOException, java.sql.SQLException {
        class Scan {
            final List<QueryAssets.Revision> revisions = new ArrayList<>();
            final List<PublicationReview.Board> boards = new ArrayList<>();
            long size;
            int heads;
            int scanned;

            void count(Object value) throws IOException {
                size += codec.encodedSize(value);
                if (size > WORKBENCH_INVENTORY_BYTES) {
                    throw new Query.ResultLimit("发布资产快照超过16 MiB");
                }
            }

            void revision(QueryAssets.Revision value) throws IOException, java.sql.SQLException {
                reviewDeadline(deadline);
                if (revisions.size() >= 2048) {
                    throw new Query.ResultLimit("发布影响分析最多2048个查询修订");
                }
                count(value);
                revisions.add(value);
            }

            void board(String owner, WorkbenchBoardStore.Entry entry)
                    throws IOException, java.sql.SQLException {
                reviewDeadline(deadline);
                if (++scanned > 4096) {
                    throw new Query.ResultLimit("发布影响分析最多扫描4096个看板");
                }
                var document = entry.document();
                if (document != null
                        && document.content().cards().stream().noneMatch(card -> graph.equals(card.graph()))) {
                    return;
                }
                if (document == null && !owner.equals(graph)) {
                    return;
                }
                if (boards.size() >= 256) {
                    throw new Query.ResultLimit("发布影响分析最多256个相关看板");
                }
                var value = new PublicationReview.Board(
                        owner,
                        entry.id(),
                        document == null ? 0 : document.revision(),
                        document == null ? null : document.content());
                count(value);
                boards.add(value);
            }
        }
        var scan = new Scan();
        String after = null;
        do {
            reviewDeadline(deadline);
            after = queries.visitQueries(graph, after, 100, head -> {
                if (++scan.heads > 512) {
                    throw new Query.ResultLimit("发布影响分析最多512个查询资产");
                }
                Long before = null;
                do {
                    // 列表已确认的当前头覆盖整个资产扫描；历史分页不再重读头或已解码的正文。
                    before = queries.visitHistory(graph, head, before, 100, scan::revision,
                            () -> reviewDeadline(deadline));
                } while (before != null);
            });
        } while (after != null);
        // 旧独立卡片可以引用另一张图，不能只扫描目标图自己的看板。
        var owners = new TreeSet<String>();
        owners.add(graph);
        owners.addAll(documents.graphNames(DocumentStorage.GraphListing.BOARD_OWNERS, null, 1025));
        if (owners.size() > 1024) {
            throw new Query.ResultLimit("发布影响分析最多扫描1024个看板所属图");
        }
        for (String owner : owners) {
            String cursor = null;
            do {
                reviewDeadline(deadline);
                cursor = boards.visitBoards(owner, cursor, 100, entry -> scan.board(owner, entry));
            } while (cursor != null);
        }
        return new PublicationReview.Inventory(
                List.copyOf(scan.revisions),
                List.copyOf(scan.boards),
                codec.inventoryDigest(scan.revisions, scan.boards));
    }

    private MetadataFileLock lock() throws IOException {
        return MetadataFileLock.acquireDocuments(
                processLock,
                lockDirectory.resolve(".write.lock"),
                documents,
                () -> new MetadataFailure(STORE_BUSY, "工作台配置正在更新，请稍后重新读取"));
    }

    private DocumentKey reviewFile(String graph, String publication, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(publication);
        SchemaPublication.validateModel(id);
        return DIRECTORY.child("publication-reviews")
                .child(graph)
                .child(publication)
                .child(id + ".json");
    }

    private DocumentKey reportFile(String kind, String graph, String id) {
        if (!Set.of("validation", "quality").contains(kind)) {
            throw new IllegalArgumentException("无效的草稿报告种类");
        }
        MappingStore.validateGraph(graph);
        SchemaPublication.validateModel(id);
        return DIRECTORY.child("reviews").child(graph).child(id).child(kind + ".json");
    }

    private void directories(DocumentKey target) throws IOException {
        documents.createDirectories(target);
    }

    private static void reviewDeadline(long deadline) throws java.sql.SQLTimeoutException {
        if (System.nanoTime() - deadline >= 0) {
            throw new java.sql.SQLTimeoutException("发布资产扫描预算已耗尽");
        }
    }

    private static MetadataFailure conflict(String message) {
        return new MetadataFailure(VERSION_CONFLICT, message);
    }
}
