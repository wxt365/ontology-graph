package org.ontograph.metadata;

import java.io.IOException;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.DocumentKey;
import org.ontograph.metadata.storage.DocumentStorage;
import org.ontograph.metadata.storage.GraphName;
import org.ontograph.metadata.storage.MetadataFileLock;

import static org.ontograph.metadata.MetadataFailure.Reason.*;

/**
 * 管理映射版本、条件发布、发布标识恢复及历史可见性，不负责业务数据查询。
 * <p>当前映射是唯一提交点：先保存历史和发布索引，最后推进当前映射。
 * FILE依靠进程锁/文件锁与原子替换；共享库依靠图锁及事务，调用方不直接选择物理路径。
 * 中断遗留的未来历史或发布索引不能单独证明提交成功。
 */
public final class MappingStore {
    private static final int MAX_MAPPING_BYTES = MappingDocumentCodec.MAX_MAPPING_BYTES;
    // 先在 JVM 内互斥，再打开文件锁通道，避免关闭竞争通道时影响同进程已持有的 POSIX 锁。
    private static final Map<Path, ReentrantLock> PROCESS_LOCKS = new ConcurrentHashMap<>();

    public record Published(long version, Schema schema,
                            @JsonInclude(JsonInclude.Include.NON_NULL) SchemaPublication publication) {
        public Published(long version, Schema schema) {
            this(version, schema, null);
        }
    }

    public record Versions(long currentVersion, List<Long> versions, Long nextBeforeVersion) {
    }

    @FunctionalInterface
    interface AtomicWriter {
        void write(Path target, byte[] content) throws IOException;
    }

    @FunctionalInterface
    public interface ColumnCheck {
        void validate(Map<String, Map<String, String>> columns);
    }

    @FunctionalInterface
    public interface PreparedPublication {
        Published commit() throws IOException, SQLException;
    }

    private final Path lockDirectory;
    private final MappingDocumentCodec codec;
    private final AtomicWriter writer;
    private final ReentrantLock processLock;
    private final MetadataDocuments documents;

    public MappingStore(Path directory, ObjectMapper json) throws IOException {
        this(directory, json, MappingStore::writeAtomically, null);
    }

    // 写入替身仅用于在测试中精确模拟提交前后的磁盘故障。
    MappingStore(Path directory, ObjectMapper json, AtomicWriter writer) throws IOException {
        this(directory, json, writer, null);
    }

    public MappingStore(Path directory, ObjectMapper json, MetadataDatabase database) throws IOException {
        this(directory, json, MappingStore::writeAtomically, database);
    }

    private MappingStore(Path directory, ObjectMapper json, AtomicWriter writer, MetadataDatabase database) throws IOException {
        this.documents = new MetadataDocuments(directory, database);
        this.lockDirectory = directory.toAbsolutePath().normalize();
        if (!documents.shared()) documents.createDirectories(DocumentKey.ROOT);
        this.processLock = !documents.shared() ? PROCESS_LOCKS.computeIfAbsent(lockDirectory.toRealPath(), path -> new ReentrantLock()) : null;
        this.codec = new MappingDocumentCodec(json);
        this.writer = Objects.requireNonNull(writer);
    }

    /**
     * 未发布返回null；每次回读均走严格解码，不能用旧内存副本掩盖文档损坏或外部更新。
     */
    public Published current(String graph) throws IOException {
        return read(file(graph));
    }

    /**
     * 离线验证读取已选定的文档；引用/提交点校验仍由validateSnapshotDocument负责。
     */
    public Published snapshotDocument(String key) throws IOException {
        var document = new DocumentKey(key);
        document.graph();
        var value = read(document);
        if (value == null) throw new IOException("迁移映射文档缺失：" + key);
        return value;
    }

    /**
     * 只保留汇总版本；每批最多两份4 MiB映射，逐份复用当前文档校验。
     */
    public Map<String, Long> currentVersions(Collection<String> graphs) throws IOException {
        var names = new ArrayList<>(new LinkedHashSet<>(graphs));
        var versions = new LinkedHashMap<String, Long>();
        for (int offset = 0; offset < names.size(); offset += 2) {
            var selected = names.subList(offset, Math.min(offset + 2, names.size()));
            var paths = selected.stream().map(this::file).toList();
            var encoded = documents.readBatch(paths, MAX_MAPPING_BYTES);
            for (int index = 0; index < selected.size(); index++) {
                var value = readBytes(encoded.get(paths.get(index)));
                if (value != null) versions.put(selected.get(index), value.version());
            }
        }
        return Collections.unmodifiableMap(versions);
    }

    /**
     * 离线迁移仍按当前提交点判定历史；未来候选可保留，但不能成为已提交版本。
     */
    public void validateSnapshotDocument(String key) throws IOException {
        MetadataDatabase.validateKey(key);
        String[] parts = key.split("/");
        String graph = MetadataDocuments.graphKey(key);
        var value = read(new DocumentKey(key));
        if (value == null) throw new IOException("迁移映射文档缺失：" + key);
        if (parts.length == 1) {
            if (!key.equals(graph + ".json")) throw new IOException("未知映射文档名称：" + key);
            version(graph, value.version());
        } else if (parts.length == 3 && parts[0].equals(".history")) {
            if (!parts[2].equals(value.version() + ".json")) throw new IOException("历史版本与路径不一致：" + key);
            var current = current(graph);
            if (current != null && value.version() <= current.version()) version(graph, value.version());
        } else if (parts.length == 3 && parts[0].equals(".publications")) {
            if (value.publication() == null || !parts[2].equals(value.publication().publicationId() + ".json"))
                throw new IOException("发布索引与路径不一致：" + key);
            publication(graph, value.publication().publicationId());
        } else throw new IOException("未知映射文档路径：" + key);
    }

    public Set<String> names(String after, int limit) throws IOException {
        return new TreeSet<>(documents.graphNames(DocumentStorage.GraphListing.PUBLISHED, after, limit));
    }

    public Published version(String graph, long version) throws IOException {
        validateVersion(version);
        var current = requireCurrent(graph);
        return version(graph, version, current);
    }

    /**
     * 游标只向旧版本推进；只公开当前提交点及之前的版本，隐藏写入中或失败遗留的未来文件。
     */
    public Versions versions(String graph, Long beforeVersion, int limit) throws IOException {
        validateGraph(graph);
        if (beforeVersion != null) validateVersion(beforeVersion);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit 必须在 1 到 100 之间");
        var current = requireCurrent(graph);
        var selected = new TreeSet<Long>();
        if (beforeVersion == null || current.version < beforeVersion) selected.add(current.version);
        DocumentKey history = history(graph);
        if (documents.exists(history)) try (var files = documents.entries(history, true)) {
            for (DocumentKey path : files) {
                String name = path.name();
                if (!name.matches("[1-9][0-9]{0,18}\\.json")) continue;
                long candidate;
                try {
                    candidate = Long.parseLong(name.substring(0, name.length() - 5));
                } catch (NumberFormatException error) {
                    continue;
                }
                if (candidate > current.version || beforeVersion != null && candidate >= beforeVersion) continue;
                selected.add(candidate);
                if (selected.size() > limit + 1) selected.pollFirst();
            }
        }
        var values = new ArrayList<>(selected.descendingSet());
        boolean more = values.size() > limit;
        if (more) values.removeLast();
        // 仅验证当前页，不将所有历史映射读进内存；损坏版本不能伪装成可回滚版本。
        for (long value : values) version(graph, value, current);
        return new Versions(current.version, List.copyOf(values), more ? values.getLast() : null);
    }

    public Published publish(String graph, Schema schema, Connection db) throws SQLException, IOException {
        return publish(graph, schema, null, db);
    }

    public Published publish(String graph, Schema schema, Long expectedVersion, Connection db) throws SQLException, IOException {
        return publish(graph, schema, expectedVersion, null, null, db);
    }

    public Published publishModel(String graph, Schema schema, SchemaPublication publication, Connection db) throws SQLException, IOException {
        return publishModel(graph, schema, publication, null, db);
    }

    public Published publishModel(String graph, Schema schema, SchemaPublication publication, ColumnCheck check, Connection db) throws SQLException, IOException {
        SchemaPublication.validate(publication);
        return publish(graph, schema, publication.expectedVersion(), publication, check, db);
    }

    private Published publish(String graph, Schema schema, Long expectedVersion, SchemaPublication publication, ColumnCheck check, Connection db) throws SQLException, IOException {
        validateGraph(graph);
        Schema.validate(schema);
        validateExpected(expectedVersion);
        if (documents.shared() && !documents.inTransaction()) {
            // 源表校验先完成，持有元数据图锁期间只做短事务提交。
            var committed = publication == null ? null : committedPublication(graph, schema, publication);
            if (committed != null) return committed;
            validateForPublication(schema, check, db);
            return documents.transaction(Set.of(graph), () -> publishValidated(graph, schema, expectedVersion, publication));
        }
        try (var lock = MetadataFileLock.acquireDocuments(processLock, lockDirectory.resolve(".metadata.lock"), documents, MappingStore::busy)) {
            // 幂等检查必须先于当前版本前提；原请求成功后，当前版本可以已经前进。
            if (publication != null) {
                var committed = committedPublication(graph, schema, publication);
                if (committed != null) return committed;
            }
            var previous = current(graph);
            checkExpected(previous, expectedVersion);
            var ordinary = next(previous, schema);
            var next = new Published(ordinary.version, schema, publication);
            byte[] bytes = encode(next);
            if (publication != null) reservePublication(graph, next, bytes);
            validateForPublication(schema, check, db);
            commit(graph, previous, next, bytes);
            return next;
        }
    }

    private static void validateForPublication(Schema schema, ColumnCheck check, Connection db) throws SQLException {
        if (check == null) validateColumns(schema, db);
        else {
            var columns = new HashMap<String, Map<String, String>>();
            validateColumns(schema, db, columns, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5), null);
            check.validate(columns);
        }
    }

    /**
     * 调用前须完成源端校验；事务内仍重核当前版本和发布标识。
     */
    private Published publishValidated(String graph, Schema schema, Long expectedVersion, SchemaPublication publication) throws IOException {
        validateGraph(graph);
        Schema.validate(schema);
        validateExpected(expectedVersion);
        if (publication != null) {
            SchemaPublication.validate(publication);
            if (!Objects.equals(expectedVersion, publication.expectedVersion()))
                throw new IllegalArgumentException("发布基准版本不一致");
        }
        if (!documents.shared() || !documents.inTransaction())
            throw new IllegalStateException("预校验提交仅用于共享库事务");
        if (publication != null) {
            var existing = committedPublication(graph, schema, publication);
            if (existing != null) return existing;
        }
        var previous = current(graph);
        checkExpected(previous, expectedVersion);
        var ordinary = next(previous, schema);
        var next = new Published(ordinary.version, schema, publication);
        byte[] bytes = encode(next);
        if (publication != null) reservePublication(graph, next, bytes);
        commit(graph, previous, next, bytes);
        return next;
    }

    public boolean shared() {
        return documents.shared();
    }

    /**
     * 源端校验不占用元数据库事务；返回的提交能力绑定本次校验的完整不可变参数。
     */
    public PreparedPublication prepareModel(String graph, Schema schema, SchemaPublication publication, ColumnCheck check, Connection db) throws IOException, SQLException {
        validateGraph(graph);
        Schema.validate(schema);
        SchemaPublication.validate(publication);
        if (!documents.shared()) throw new IllegalStateException("预校验事务提交仅用于共享元数据库");
        var committed = committedPublication(graph, schema, publication);
        if (committed != null) return () -> committed;
        checkExpected(graph, publication.expectedVersion());
        validateForPublication(schema, check, db);
        return () -> documents.transaction(Set.of(graph), () -> publishValidated(graph, schema, publication.expectedVersion(), publication));
    }

    /**
     * 已提交时直接返回原映射，调用方可在借连接或申请查询额度之前完成重试。
     */
    public Published committedPublication(String graph, Schema schema, SchemaPublication publication) throws IOException {
        validateGraph(graph);
        SchemaPublication.validate(publication);
        var planned = publicationRecord(graph, publication.publicationId());
        if (planned == null) return null;
        if (!planned.publication.equals(publication) || !planned.schema.equals(schema))
            throw new MetadataFailure(VERSION_CONFLICT, "publicationId 已绑定其他模型修订、基准版本或映射内容");
        return isCommitted(graph, planned) ? planned : null;
    }

    public SchemaPublication.Result publication(String graph, String id) throws IOException {
        var planned = publicationRecord(graph, id);
        return planned == null ? null : planned.publication.result(isCommitted(graph, planned) ? planned.version : null);
    }

    private Published publicationRecord(String graph, String id) throws IOException {
        DocumentKey path = publicationFile(graph, id);
        var planned = read(path);
        if (planned != null && (planned.publication == null || !id.equals(planned.publication.publicationId())))
            throw new IOException("发布索引与标识不一致");
        return planned;
    }

    /**
     * 预写索引不是提交证据；必须由当前提交点及对应历史共同确认，不能公开孤立未来版本。
     */
    private boolean isCommitted(String graph, Published planned) throws IOException {
        var current = current(graph);
        if (current == null || current.version < planned.version) return false;
        Published actual;
        try {
            actual = version(graph, planned.version, current);
        } catch (MetadataFailure error) {
            throw new IOException("发布索引对应的历史缺失", error);
        }
        if (actual.publication == null || !actual.publication.publicationId().equals(planned.publication.publicationId()))
            return false;
        if (!actual.equals(planned)) throw new IOException("发布索引与已提交映射不一致");
        return true;
    }

    private void reservePublication(String graph, Published planned, byte[] bytes) throws IOException {
        DocumentKey path = publicationFile(graph, planned.publication.publicationId());
        if (documents.exists(path)) return; // 已在同一写锁内校验绑定；不可覆盖已保留的标识。
        if (!documents.shared()) documents.createDirectories(path.parent());
        write(path, bytes);
    }

    private DocumentKey publicationFile(String graph, String id) {
        validateGraph(graph);
        SchemaPublication.validateId(id);
        return new DocumentKey(".publications").child(graph).child(id + ".json");
    }

    /**
     * 重新校验历史映射的当前Doris表列，再以新版本提交；expectedVersion保护并发编辑。
     */
    public Published rollback(String graph, long version, long expectedVersion, Connection db) throws SQLException, IOException {
        validateGraph(graph);
        validateVersion(version);
        if (expectedVersion < 1) throw new IllegalArgumentException("expectedVersion 必须为正整数");
        if (documents.shared() && !documents.inTransaction()) {
            var target = version(graph, version);
            validateColumns(target.schema, db);
            return documents.transaction(Set.of(graph), () -> publishValidated(graph, target.schema, expectedVersion, null));
        }
        try (var lock = MetadataFileLock.acquireDocuments(processLock, lockDirectory.resolve(".metadata.lock"), documents, MappingStore::busy)) {
            var previous = requireCurrent(graph);
            checkExpected(previous, expectedVersion);
            var target = version(graph, version, previous);
            var next = next(previous, target.schema);
            byte[] bytes = encode(next);
            // 历史版本的表列或类型可能已变化，回滚不能绕过当前 Doris 元数据校验。
            validateColumns(target.schema, db);
            commit(graph, previous, next, bytes);
            return next;
        }
    }

    /**
     * 服务层可先拒绝过时编辑，写锁内仍会再次检查，预检不构成并发正确性依据。
     */
    public void checkExpected(String graph, Long expectedVersion) throws IOException {
        validateGraph(graph);
        validateExpected(expectedVersion);
        if (expectedVersion != null) checkExpected(current(graph), expectedVersion);
    }

    private static void validateExpected(Long expectedVersion) {
        if (expectedVersion != null && expectedVersion < 0)
            throw new IllegalArgumentException("expectedVersion 不能为负数");
    }

    private static void validateVersion(long version) {
        if (version < 1) throw new IllegalArgumentException("version 必须为正整数");
    }

    private static void checkExpected(Published previous, Long expectedVersion) {
        long actual = previous == null ? 0 : previous.version;
        if (expectedVersion != null && expectedVersion != actual)
            throw new MetadataFailure(VERSION_CONFLICT, "映射版本已变化，当前版本为 " + actual + "，请重新读取后操作");
    }

    private Published requireCurrent(String graph) throws IOException {
        var current = current(graph);
        if (current == null) throw new MetadataFailure(GRAPH_NOT_FOUND, "图尚未发布");
        return current;
    }

    private Published version(String graph, long version, Published current) throws IOException {
        if (version > current.version) throw new MetadataFailure(VERSION_NOT_FOUND, "映射历史版本不存在");
        var archived = read(history(graph).child(version + ".json"));
        if (archived != null && archived.version != version) throw new IOException("历史映射版本与文件名不一致");
        if (version == current.version) {
            if (archived != null && !archived.equals(current)) throw new IOException("当前映射与同版本历史不一致");
            return current; // 旧部署仅有当前文件；不伪造升级前已被覆盖的版本。
        }
        if (archived == null) throw new MetadataFailure(VERSION_NOT_FOUND, "映射历史版本不存在");
        return archived;
    }

    private static Published next(Published previous, Schema schema) throws IOException {
        if (previous != null && previous.version == Long.MAX_VALUE) throw new IOException("映射版本已达到上限");
        return new Published(previous == null ? 1 : previous.version + 1, schema);
    }

    private byte[] encode(Published published) throws IOException {
        return codec.encode(published);
    }

    /**
     * 调用者已持有写锁/事务；写入顺序决定可见性，最后一步失败时不得把预写历史当成新当前版本。
     */
    private void commit(String graph, Published previous, Published next, byte[] bytes) throws IOException {
        DocumentKey history = history(graph);
        if (!documents.shared()) documents.createDirectories(history);
        if (previous != null) {
            var archived = version(graph, previous.version, previous);
            DocumentKey oldFile = history.child(previous.version + ".json");
            if (!documents.exists(oldFile)) write(oldFile, encode(archived));
        }
        // next 尚未提交，可能存在上次中断遗留的同名文件；持锁替换后才推进唯一提交点。
        write(history.child(next.version + ".json"), bytes);
        write(file(graph), bytes);
    }

    private Published read(DocumentKey path) throws IOException {
        return readBytes(documents.read(path, MAX_MAPPING_BYTES));
    }

    private Published readBytes(byte[] bytes) throws IOException {
        return codec.decode(bytes);
    }

    private void write(DocumentKey path, byte[] bytes) throws IOException {
        if (!documents.shared()) writer.write(documents.path(path), bytes);
        else documents.write(path, bytes);
    }

    private static MetadataFailure busy() {
        return new MetadataFailure(STORE_BUSY, "映射存储正在发布，请稍后重新读取当前版本");
    }

    /**
     * 保留公开原子写入口，物理落盘由FILE后端实现。
     */
    public static void writeAtomically(Path target, byte[] bytes) throws IOException {
        MetadataDocuments.writeAtomically(target, bytes);
    }

    private DocumentKey file(String graph) {
        validateGraph(graph);
        return new DocumentKey(graph + ".json");
    }

    private DocumentKey history(String graph) {
        validateGraph(graph);
        return new DocumentKey(".history").child(graph);
    }

    public static void graphNames(Path directory, String after, int limit, NavigableSet<String> result) throws IOException {
        var documents = new MetadataDocuments(directory, (MetadataDatabase) null);
        for (String name : documents.graphNames(DocumentStorage.GraphListing.PUBLISHED, after, limit)) {
            result.add(name);
            if (result.size() > limit) result.pollLast();
        }
    }

    public static void validateGraph(String graph) {
        new GraphName(graph);
    }

    public static Map<String, Map<String, String>> nativeColumns(Schema schema, Connection db,
            long deadline, QueryCancellation cancellation) throws SQLException {
        return DorisSchemaValidator.nativeColumns(schema, db, deadline, cancellation);
    }

    private static void validateColumns(Schema schema, Connection db) throws SQLException {
        DorisSchemaValidator.validate(schema, db);
    }

    /**
     * 公开入口保持兼容，源端元数据校验由Doris专用组件承担。
     */
    public static void validateColumns(Schema schema, Connection db, Map<String, Map<String, String>> tables,
                                       long deadline, QueryCancellation cancellation) throws SQLException {
        DorisSchemaValidator.validate(schema, db, tables, deadline, cancellation);
    }
}
