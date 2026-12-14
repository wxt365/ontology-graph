package org.ontograph.workbench;

import static org.ontograph.metadata.MetadataFailure.Reason.STORE_BUSY;
import static org.ontograph.metadata.MetadataFailure.Reason.VERSION_CONFLICT;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.MetadataFileLock;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 看板文档及分页存储边界。
 *
 * <p>默认看板仍使用原有dashboards路径，多看板仍使用boards路径；写入时保留卡片
 * 引用图集合的共享元数据库事务和工作台文件锁。WorkbenchStore只保留兼容门面。
 */
final class WorkbenchBoardStore {
    private static final DocumentKey DIRECTORY = new DocumentKey(".workbench");

    private final MetadataDocuments documents;
    private final WorkbenchCodec codec;
    private final ReentrantLock processLock;
    private final Path lockDirectory;

    WorkbenchBoardStore(
            MetadataDocuments documents,
            WorkbenchCodec codec,
            ReentrantLock processLock,
            Path lockDirectory) {
        this.documents = documents;
        this.codec = codec;
        this.processLock = processLock;
        this.lockDirectory = lockDirectory;
    }

    @FunctionalInterface
    interface Visitor<T, E extends Exception> {
        void accept(T value) throws IOException, E;
    }

    record Entry(String id, WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> document) {
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(String graph)
            throws IOException {
        return read(boardFile(graph, "default"));
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> dashboard(
            String graph,
            long expected,
            WorkbenchDocuments.Dashboard content)
            throws IOException {
        return board(graph, "default", expected, content);
    }

    record BoardSummary(String id, String title, long revision) {
    }

    record Boards(List<BoardSummary> items, String nextAfter) {
    }

    static void boardId(String id) {
        if (!"default".equals(id)) {
            SchemaPublication.validateId(id);
        }
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(
            String graph,
            String id)
            throws IOException {
        return read(boardFile(graph, id));
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> board(
            String graph,
            String id,
            long expected,
            WorkbenchDocuments.Dashboard content)
            throws IOException {
        codec.validate(content);
        return write(boardFile(graph, id), expected, content);
    }

    Boards boards(String graph, String after, int limit) throws IOException {
        var values = new ArrayList<BoardSummary>();
        String next = visitBoards(graph, after, limit, entry -> {
            var document = entry.document();
            values.add(new BoardSummary(
                    entry.id(),
                    document == null ? "默认看板" : document.content().title(),
                    document == null ? 0 : document.revision()));
        });
        return new Boards(List.copyOf(values), next);
    }

    <E extends Exception> String visitBoards(
            String graph,
            String after,
            int limit,
            Visitor<Entry, E> visitor)
            throws IOException, E {
        MappingStore.validateGraph(graph);
        if (after != null) {
            boardId(after);
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit必须为1到100");
        }
        var ids = new TreeSet<String>();
        if (after == null || "default".compareTo(after) > 0) {
            ids.add("default");
        }
        DocumentKey folder = DIRECTORY.child("boards").child(graph);
        // default是独立的旧路径别名，不参与UUID目录查询，也不能改变排序位置。
        ids.addAll(documents.uuidNames(folder, after, limit + 1));
        while (ids.size() > limit + 1) {
            ids.pollLast();
        }
        boolean more = ids.size() > limit;
        if (more) {
            ids.pollLast();
        }
        var selected = new ArrayList<>(ids);
        for (int offset = 0; offset < selected.size(); offset += 4) {
            var names = selected.subList(offset, Math.min(offset + 4, selected.size()));
            var paths = names.stream().map(id -> boardFile(graph, id)).toList();
            var encoded = documents.readBatch(paths, WORKBENCH_DOCUMENT_BYTES);
            for (int index = 0; index < names.size(); index++) {
                String id = names.get(index);
                var document = readBytes(encoded.get(paths.get(index)));
                if (document == null && !id.equals("default")) {
                    throw new IOException("看板读取期间缺失");
                }
                visitor.accept(new Entry(id, document));
            }
        }
        return more ? ids.last() : null;
    }

    private DocumentKey boardFile(String graph, String id) {
        MappingStore.validateGraph(graph);
        boardId(id);
        return "default".equals(id)
                ? DIRECTORY.child("dashboards").child(graph + ".json")
                : DIRECTORY.child("boards").child(graph).child(id + ".json");
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> read(DocumentKey target)
            throws IOException {
        return readBytes(documents.read(target, WORKBENCH_DOCUMENT_BYTES));
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> readBytes(byte[] bytes)
            throws IOException {
        return codec.document(bytes, WorkbenchDocuments.Dashboard.class);
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Dashboard> write(
            DocumentKey target,
            long expected,
            WorkbenchDocuments.Dashboard content)
            throws IOException {
        if (expected < 0) {
            throw new IllegalArgumentException("expectedRevision 不能为负数");
        }
        if (documents.shared() && !documents.inTransaction()) {
            var graphs = new TreeSet<String>();
            graphs.add(target.graph());
            content.cards().forEach(card -> graphs.add(card.graph()));
            var previous = read(target);
            if (previous != null) {
                previous.content().cards().forEach(card -> graphs.add(card.graph()));
            }
            return documents.transactionIo(graphs, () -> write(target, expected, content));
        }
        try (var lock = MetadataFileLock.acquireDocuments(
                processLock,
                lockDirectory.resolve(".write.lock"),
                documents,
                () -> new MetadataFailure(STORE_BUSY, "工作台配置正在更新，请稍后重新读取"))) {
            var previous = read(target);
            long current = previous == null ? 0 : previous.revision();
            if (current != expected) {
                throw new MetadataFailure(
                        VERSION_CONFLICT,
                        "工作台配置已变化，当前 revision 为 " + current + "，请重新读取后处理冲突");
            }
            if (current == Long.MAX_VALUE) {
                throw new IOException("工作台 revision 已达到上限");
            }
            var next = new WorkbenchDocuments.Document<>(current + 1, content);
            byte[] bytes = codec.document(next);
            documents.createDirectories(target.parent());
            documents.write(target, bytes);
            return next;
        }
    }
}
