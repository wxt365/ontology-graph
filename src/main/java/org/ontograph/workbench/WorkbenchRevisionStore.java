package org.ontograph.workbench;

import static org.ontograph.metadata.MetadataFailure.Reason.STORE_BUSY;
import static org.ontograph.metadata.MetadataFailure.Reason.VERSION_CONFLICT;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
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
 * 草稿、不可变模型和发布意向的存储边界。
 *
 * <p>草稿保存使用独立CAS修订；模型按完整内容摘要冻结；发布意向把模型修订、草稿
 * 修订和期望映射版本绑定在一起。三者共用原工作台锁和FILE/JDBC事务，不改变门面合同。
 */
final class WorkbenchRevisionStore {
    private static final DocumentKey DIRECTORY = new DocumentKey(".workbench");

    private final MetadataDocuments documents;
    private final WorkbenchCodec codec;
    private final ReentrantLock processLock;
    private final Path lockDirectory;

    WorkbenchRevisionStore(
            MetadataDocuments documents,
            WorkbenchCodec codec,
            ReentrantLock processLock,
            Path lockDirectory) {
        this.documents = documents;
        this.codec = codec;
        this.processLock = processLock;
        this.lockDirectory = lockDirectory;
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(String graph)
            throws IOException {
        return read(draftFile(graph));
    }

    WorkbenchDocuments.Document<WorkbenchDocuments.Draft> draft(
            String graph,
            long expected,
            WorkbenchDocuments.Draft content)
            throws IOException {
        codec.validate(content);
        return write(draftFile(graph), expected, content);
    }

    WorkbenchDocuments.ModelRevision captured(String graph, long draftRevision)
            throws IOException {
        if (draftRevision < 1) {
            throw new IllegalArgumentException("draftRevision 必须为正整数");
        }
        var document = draft(graph);
        if (document == null || document.revision() != draftRevision) {
            throw conflict("草稿 revision 已变化，请重新读取后操作");
        }
        return model(graph, codec.modelId(draftRevision, document.content()));
    }

    WorkbenchDocuments.ModelRevision capture(String graph, long draftRevision)
            throws IOException {
        MappingStore.validateGraph(graph);
        if (draftRevision < 1) {
            throw new IllegalArgumentException("draftRevision 必须为正整数");
        }
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transactionIo(
                    Set.of(graph),
                    () -> capture(graph, draftRevision));
        }
        try (var lock = lock()) {
            return captureLocked(graph, draftRevision);
        }
    }

    WorkbenchDocuments.PublicationIntent prepare(
            String graph,
            String id,
            long draftRevision)
            throws IOException {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        if (draftRevision < 1) {
            throw new IllegalArgumentException("draftRevision 必须为正整数");
        }
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transactionIo(
                    Set.of(graph),
                    () -> prepare(graph, id, draftRevision));
        }
        try (var lock = lock()) {
            var previous = intent(graph, id);
            if (previous != null) {
                if (previous.draftRevision() != draftRevision) {
                    throw conflict("publicationId 已绑定其他草稿修订");
                }
                checkModel(previous, model(graph, previous.modelRevision()));
                return previous;
            }
            var revision = captureLocked(graph, draftRevision);
            var publication = new WorkbenchDocuments.PublicationIntent(
                    id,
                    revision.id(),
                    draftRevision,
                    revision.content().baseVersion());
            var path = intentFile(graph, id);
            directories(path.parent());
            documents.write(path, codec.intent(publication));
            return publication;
        }
    }

    WorkbenchDocuments.ModelRevision model(String graph, String id) throws IOException {
        return codec.model(readBytes(modelFile(graph, id), WORKBENCH_REVISION_BYTES), id);
    }

    WorkbenchDocuments.PublicationIntent intent(String graph, String id) throws IOException {
        return codec.intent(readBytes(intentFile(graph, id), 16384), id);
    }

    java.util.Set<String> intents(String graph, String after, int limit) throws IOException {
        MappingStore.validateGraph(graph);
        if (after != null) {
            SchemaPublication.validateId(after);
        }
        if (limit < 1 || limit > 101) {
            throw new IllegalArgumentException("limit 必须在 1 到 101 之间");
        }
        return new TreeSet<>(documents.uuidNames(
                DIRECTORY.child("publications").child(graph), after, limit));
    }

    static void checkModel(
            WorkbenchDocuments.PublicationIntent intent,
            WorkbenchDocuments.ModelRevision model)
            throws IOException {
        if (model == null
                || !model.id().equals(intent.modelRevision())
                || model.draftRevision() != intent.draftRevision()
                || model.content().baseVersion() != intent.expectedVersion()) {
            throw new IOException("发布关联的不可变模型修订缺失或不一致");
        }
    }

    WorkbenchDocuments.ModelRevision captureLocked(String graph, long draftRevision)
            throws IOException {
        var document = draft(graph);
        if (document == null || document.revision() != draftRevision) {
            throw conflict("草稿 revision 已变化，请重新读取后操作");
        }
        String id = codec.modelId(draftRevision, document.content());
        var revision = new WorkbenchDocuments.ModelRevision(id, draftRevision, document.content());
        var existing = model(graph, id);
        if (existing != null) {
            if (!existing.equals(revision)) {
                throw new IOException("不可变模型修订与保存内容不一致");
            }
            return existing;
        }
        var target = modelFile(graph, id);
        directories(target.parent());
        documents.write(target, codec.model(revision));
        return revision;
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Draft> read(DocumentKey path)
            throws IOException {
        return codec.document(readBytes(path, WORKBENCH_DOCUMENT_BYTES), WorkbenchDocuments.Draft.class);
    }

    private byte[] readBytes(DocumentKey path, int limit) throws IOException {
        return documents.read(path, limit);
    }

    private WorkbenchDocuments.Document<WorkbenchDocuments.Draft> write(
            DocumentKey target,
            long expected,
            WorkbenchDocuments.Draft content)
            throws IOException {
        if (expected < 0) {
            throw new IllegalArgumentException("expectedRevision 不能为负数");
        }
        if (documents.shared() && !documents.inTransaction()) {
            return documents.transactionIo(
                    Set.of(target.graph()),
                    () -> write(target, expected, content));
        }
        try (var lock = lock()) {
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
            directories(target.parent());
            documents.write(target, codec.document(next));
            return next;
        }
    }

    private MetadataFileLock lock() throws IOException {
        return MetadataFileLock.acquireDocuments(
                processLock,
                lockDirectory.resolve(".write.lock"),
                documents,
                () -> new MetadataFailure(STORE_BUSY, "工作台配置正在更新，请稍后重新读取"));
    }

    private DocumentKey draftFile(String graph) {
        MappingStore.validateGraph(graph);
        return DIRECTORY.child("drafts").child(graph + ".json");
    }

    private DocumentKey modelFile(String graph, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateModel(id);
        return DIRECTORY.child("models").child(graph).child(id + ".json");
    }

    private DocumentKey intentFile(String graph, String id) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        return DIRECTORY.child("publications").child(graph).child(id + ".json");
    }

    private void directories(DocumentKey target) throws IOException {
        documents.createDirectories(target);
    }

    private static MetadataFailure conflict(String message) {
        return new MetadataFailure(VERSION_CONFLICT, message);
    }
}
