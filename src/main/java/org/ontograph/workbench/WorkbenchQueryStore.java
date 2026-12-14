package org.ontograph.workbench;

import static org.ontograph.metadata.MetadataFailure.Reason.STORE_BUSY;
import static org.ontograph.metadata.MetadataFailure.Reason.VERSION_CONFLICT;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.concurrent.locks.ReentrantLock;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.MetadataFileLock;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 查询资产及其历史修订的持久化边界。
 *
 * <p>查询正文、历史快照和CAS保存必须使用同一把工作台锁；该类只负责这组文档，
 * 不参与看板、发布意向或影响分析。WorkbenchStore保留同名门面方法，避免业务服务
 * 直接依赖存储分域的实现细节。
 */
final class WorkbenchQueryStore {
    private static final DocumentKey DIRECTORY = new DocumentKey(".workbench");

    private final MetadataDocuments documents;
    private final WorkbenchCodec codec;
    private final ReentrantLock processLock;
    private final Path lockDirectory;
    private final Supplier<MetadataFailure> busy;

    WorkbenchQueryStore(
            MetadataDocuments documents,
            WorkbenchCodec codec,
            ReentrantLock processLock,
            Path lockDirectory) {
        this.documents = documents;
        this.codec = codec;
        this.processLock = processLock;
        this.lockDirectory = lockDirectory;
        this.busy = () -> new MetadataFailure(STORE_BUSY, "工作台配置正在更新，请稍后重新读取");
    }

    @FunctionalInterface
    interface Visitor<T, E extends Exception> {
        void accept(T value) throws IOException, E;
    }

    @FunctionalInterface
    interface ScanCheck<E extends Exception> {
        void check() throws E;
    }

    QueryAssets.Revision query(String graph, String id) throws IOException {
        return queryFile(queryPath(graph, id), id);
    }

    QueryAssets.Revision query(String graph, String id, long revision) throws IOException {
        if (revision < 1) {
            throw new IllegalArgumentException("revision必须为正整数");
        }
        var current = query(graph, id);
        if (current == null || revision > current.revision()) {
            return null;
        }
        if (revision == current.revision()) {
            return current;
        }
        return historyRecord(graph, id, revision).requireValue();
    }

    QueryHistoryRecord historyRecord(String graph, String id, long revision) throws IOException {
        var archived = codec.queryHistory(
                documents.read(queryHistory(graph, id).child(revision + ".json"), WORKBENCH_REVISION_BYTES), id);
        if (archived == null) throw new IOException("查询修订历史缺失");
        archived.requireRevision(revision);
        return archived;
    }

    QueryAssets.Page queries(String graph, String after, int limit) throws IOException {
        var values = new ArrayList<QueryAssets.Summary>();
        String next = visitQueries(graph, after, limit, value -> values.add(QueryAssets.summary(value)));
        return new QueryAssets.Page(List.copyOf(values), next);
    }

    <E extends Exception> String visitQueries(
            String graph,
            String after,
            int limit,
            Visitor<QueryAssets.Revision, E> visitor)
            throws IOException, E {
        MappingStore.validateGraph(graph);
        if (after != null) {
            SchemaPublication.validateId(after);
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit必须为1到100");
        }
        var names = documents.uuidNames(
                DIRECTORY.child("queries").child(graph), after, limit + 1);
        boolean more = names.size() > limit;
        var selected = names.subList(0, Math.min(names.size(), limit));
        // 仅读取当前页，小批最多四份2 MiB正文，不把整页资产正文同时保留在内存。
        for (int offset = 0; offset < selected.size(); offset += 4) {
            var ids = selected.subList(offset, Math.min(offset + 4, selected.size()));
            var paths = ids.stream().map(id -> queryPath(graph, id)).toList();
            var encoded = documents.readBatch(paths, WORKBENCH_REVISION_BYTES);
            for (int index = 0; index < ids.size(); index++) {
                var value = queryBytes(encoded.get(paths.get(index)), ids.get(index));
                if (value == null) {
                    throw new IOException("查询资产读取期间缺失");
                }
                visitor.accept(value);
            }
        }
        return more ? selected.getLast() : null;
    }

    QueryAssets.History queryHistory(String graph, String id, Long before, int limit)
            throws IOException {
        if (limit < 1 || limit > 100 || before != null && before < 1) {
            throw new IllegalArgumentException("历史分页参数不合法");
        }
        // 固定一次已确认的当前头；后续并发保存不能把孤立未来历史带进这一页。
        var current = query(graph, id);
        if (current == null) {
            return null;
        }
        var values = new ArrayList<QueryAssets.Summary>();
        Long next = visitHistory(
                graph,
                current,
                before,
                limit,
                value -> values.add(QueryAssets.summary(value)),
                () -> {
                });
        return new QueryAssets.History(List.copyOf(values), next);
    }

    <E extends Exception> Long visitHistory(
            String graph,
            QueryAssets.Revision current,
            Long before,
            int limit,
            Visitor<QueryAssets.Revision, E> visitor,
            ScanCheck<E> scanCheck)
            throws IOException, E {
        String id = current.id();
        long version = before == null ? current.revision() : Math.min(current.revision(), before - 1);
        int visited = 0;
        while (version >= 1 && visited < limit) {
            scanCheck.check();
            if (version == current.revision()) {
                visitor.accept(current);
                visited++;
                version--;
                continue;
            }
            int count = (int) Math.min(4, Math.min(version, limit - visited));
            var paths = new ArrayList<DocumentKey>();
            for (int index = 0; index < count; index++) {
                paths.add(queryHistory(graph, id).child((version - index) + ".json"));
            }
            var encoded = documents.readBatch(paths, WORKBENCH_REVISION_BYTES);
            for (int index = 0; index < count; index++) {
                scanCheck.check();
                long revision = version - index;
                var archived = codec.queryHistory(encoded.get(paths.get(index)), id);
                if (archived == null) throw new IOException("查询修订历史缺失");
                archived.requireRevision(revision);
                if (archived.value() != null) visitor.accept(archived.value());
                // 到期槽位也消耗本页扫描额度，避免少量有效历史触发无界跳读。
                visited++;
            }
            version -= count;
        }
        return version >= 1 ? version + 1 : null;
    }

    QueryAssets.Revision query(
            String graph,
            String id,
            long expected,
            QueryAssets.Content content,
            QueryAssets.Validation validation)
            throws IOException {
        codec.validate(content);
        if (expected < 0) {
            throw new IllegalArgumentException("expectedRevision不能为负数");
        }
        DocumentKey target = queryPath(graph, id);
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transactionIo(
                    java.util.Set.of(graph),
                    () -> query(graph, id, expected, content, validation));
        }
        try (var lock = MetadataFileLock.acquireDocuments(
                processLock,
                lockDirectory.resolve(".write.lock"),
                documents,
                busy)) {
            var previous = query(graph, id);
            long actual = previous == null ? 0 : previous.revision();
            if (actual != expected) {
                throw new MetadataFailure(
                        VERSION_CONFLICT,
                        "查询资产已变化，当前revision为 " + actual);
            }
            if (actual == Long.MAX_VALUE) {
                throw new IOException("查询修订已达到上限");
            }
            var next = new QueryAssets.Revision(
                    id,
                    actual + 1,
                    java.time.Instant.now().toString(),
                    content,
                    validation);
            byte[] encoded = codec.query(next);
            var history = queryHistory(graph, id);
            directories(history);
            directories(target.parent());
            // 历史先写、当前文件后提交；孤立未来历史不可公开，失败重试可替换同号候选。
            documents.write(history.child(next.revision() + ".json"), encoded);
            documents.write(target, encoded);
            return next;
        }
    }

    QueryHistoryRecord snapshot(DocumentKey path, String id) throws IOException {
        byte[] encoded = documents.read(path, WORKBENCH_REVISION_BYTES);
        if (path.value().startsWith(".workbench/query-history/")) return codec.queryHistory(encoded, id);
        var value = queryBytes(encoded, id);
        return value == null ? null : new QueryHistoryRecord(value, null);
    }

    private QueryAssets.Revision queryFile(DocumentKey path, String id) throws IOException {
        return queryBytes(documents.read(path, WORKBENCH_REVISION_BYTES), id);
    }

    private QueryAssets.Revision queryBytes(byte[] encoded, String id) throws IOException {
        return codec.query(encoded, id);
    }

    private DocumentKey queryPath(String graph, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        return DIRECTORY.child("queries").child(graph).child(id + ".json");
    }

    private DocumentKey queryHistory(String graph, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        return DIRECTORY.child("query-history").child(graph).child(id);
    }

    private void directories(DocumentKey target) throws IOException {
        documents.createDirectories(target);
    }
}
