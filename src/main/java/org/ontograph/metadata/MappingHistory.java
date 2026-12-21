package org.ontograph.metadata;

import java.io.IOException;

import org.ontograph.metadata.MappingStore.Published;
import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.MetadataDocuments;

import static org.ontograph.metadata.MetadataFailure.Reason.VERSION_NOT_FOUND;

/** 历史归档和当前版本的唯一提交点。写入方负责持有文件锁或共享库事务。 */
record MappingHistory(MetadataDocuments documents, MappingDocumentCodec codec, MappingStore.AtomicWriter writer) {
    private static final int MAX_MAPPING_BYTES = MappingDocumentCodec.MAX_MAPPING_BYTES;

    Published version(String graph, long version, Published current) throws IOException {
        if (version > current.version()) throw new MetadataFailure(VERSION_NOT_FOUND, "映射历史版本不存在");
        var archived = read(history(graph).child(version + ".json"));
        if (archived != null && archived.version() != version) throw new IOException("历史映射版本与文件名不一致");
        if (version == current.version()) {
            if (archived != null && !archived.equals(current)) throw new IOException("当前映射与同版本历史不一致");
            return current; // 旧部署仅有当前文件；不伪造升级前已被覆盖的版本。
        }
        if (archived == null) throw new MetadataFailure(VERSION_NOT_FOUND, "映射历史版本不存在");
        return archived;
    }

    byte[] encode(Published published) throws IOException {
        return codec.encode(published);
    }

    /**
     * 调用者已持有写锁/事务；写入顺序决定可见性，最后一步失败时不得把预写历史当成新当前版本。
     */
    void commit(String graph, Published previous, Published next, byte[] bytes) throws IOException {
        DocumentKey history = history(graph);
        if (!documents.shared()) documents.createDirectories(history);
        if (previous != null) {
            var archived = version(graph, previous.version(), previous);
            DocumentKey oldFile = history.child(previous.version() + ".json");
            if (!documents.exists(oldFile)) write(oldFile, encode(archived));
        }
        // next 尚未提交，可能存在上次中断遗留的同名文件；持锁替换后才推进唯一提交点。
        write(history.child(next.version() + ".json"), bytes);
        write(file(graph), bytes);
    }

    Published read(DocumentKey path) throws IOException {
        return readBytes(documents.read(path, MAX_MAPPING_BYTES));
    }

    Published readBytes(byte[] bytes) throws IOException {
        return codec.decode(bytes);
    }

    void write(DocumentKey path, byte[] bytes) throws IOException {
        if (!documents.shared()) writer.write(documents.path(path), bytes);
        else documents.write(path, bytes);
    }

    DocumentKey file(String graph) {
        MappingStore.validateGraph(graph);
        return new DocumentKey(graph + ".json");
    }

    DocumentKey history(String graph) {
        MappingStore.validateGraph(graph);
        return new DocumentKey(".history").child(graph);
    }
}
