package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * 文档端口与共同预算；Path重载仅兼容旧调用者，业务读写使用DocumentKey。
 */
public final class MetadataDocuments implements DocumentStorage {
    private final Path root;
    private final DocumentStorage storage;

    public MetadataDocuments(Path root, MetadataDatabase database) {
        this(root, database == null ? new FileDocumentStorage(root) : new JdbcDocumentStorage(database), true);
    }

    private MetadataDocuments(Path root, DocumentStorage storage, boolean ignored) {
        this.root = root.toAbsolutePath().normalize();
        this.storage = Objects.requireNonNull(storage);
    }

    public static MetadataDocuments using(Path root, DocumentStorage storage) {
        return new MetadataDocuments(root, storage, true);
    }

    public Path path(DocumentKey key) {
        return root.resolve(key.value());
    }

    private DocumentKey documentKey(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) throw new IllegalArgumentException("元数据路径超出状态目录");
        return new DocumentKey(root.relativize(absolute).toString().replace('\\', '/'));
    }

    public String key(Path path) {
        return documentKey(path).value();
    }

    public String graph(Path path) {
        return documentKey(path).graph();
    }

    public static String graphKey(String key) {
        return new DocumentKey(key).graph();
    }

    private static void readLimit(int limit) {
        if (limit < 1 || limit > MetadataSizeLimits.DOCUMENT_BYTES)
            throw new IllegalArgumentException("元数据读取预算不合法，上限=" + MetadataSizeLimits.DOCUMENT_BYTES + "字节");
    }
    // 用“键数×单文档上限”约束最坏内存占用，不能等全部正文读完后才判断总量是否超限。
    // 键数乘单文档上限约束最坏内存，不等所有正文读取后才判断总量。

    private static void batchLimit(int count, int limit) {
        if (limit < 1 || limit > MetadataSizeLimits.DOCUMENT_BYTES || count > 128
                || (long) count * limit > MetadataSizeLimits.DOCUMENT_BYTES)
            throw new IllegalArgumentException("元数据批量读取预算不合法");
    }

    @Override
    public byte[] read(DocumentKey key, int limit) throws IOException {
        DocumentKey.requireDocument(key.value());
        readLimit(limit);
        return storage.read(key, limit);
    }

    @Override
    public void write(DocumentKey key, byte[] value) throws IOException {
        DocumentKey.requireDocument(key.value());
        if (value.length > MetadataSizeLimits.DOCUMENT_BYTES)
            throw new IllegalArgumentException(MetadataSizeLimits.exceeded("元数据文档",
                    MetadataSizeLimits.DOCUMENT_BYTES, value.length));
        storage.write(key, value);
    }

    @Override
    public Map<DocumentKey, byte[]> readBatch(Collection<DocumentKey> keys, int limit) throws IOException {
        batchLimit(keys.size(), limit);
        keys.forEach(key -> DocumentKey.requireDocument(key.value()));
        return Collections.unmodifiableMap(storage.readBatch(new LinkedHashSet<>(keys), limit));
    }

    @Override
    public List<String> uuidNames(DocumentKey folder, String after, int limit) throws IOException {
        DocumentKey.requireDocument(folder.value());
        if (after != null && !after.equals("default")) org.ontograph.metadata.SchemaPublication.validateId(after);
        if (limit < 1 || limit > 101) throw new IllegalArgumentException("UUID目录分页上限不合法");
        return storage.uuidNames(folder, after, limit);
    }

    @Override
    public List<String> graphNames(GraphListing listing, String after, int limit) throws IOException {
        Objects.requireNonNull(listing);
        if (after != null) new GraphName(after);
        if (limit < 1 || limit > 1025) throw new IllegalArgumentException("图名称分页上限不合法");
        return storage.graphNames(listing, after, limit);
    }

    @Override
    public boolean exists(DocumentKey key) throws IOException {
        return storage.exists(key);
    }

    @Override
    public boolean isDirectory(DocumentKey key) throws IOException {
        return storage.isDirectory(key);
    }

    @Override
    public Entries entries(DocumentKey key, boolean jsonOnly) throws IOException {
        return storage.entries(key, jsonOnly);
    }

    @Override
    public void createDirectories(DocumentKey key) throws IOException {
        storage.createDirectories(key);
    }

    @Override
    public boolean shared() {
        return storage.shared();
    }

    @Override
    public boolean inTransaction() {
        return storage.inTransaction();
    }

    @Override
    public <T> T transaction(Collection<String> graphs, Work<T> work) throws IOException, java.sql.SQLException {
        return storage.transaction(graphs, work);
    }

    @Override
    public <T> T transactionIo(Collection<String> graphs, IoWork<T> work) throws IOException {
        return storage.transactionIo(graphs, work);
    }

    public static void writeAtomically(Path target, byte[] value) throws IOException {
        FileDocumentStorage.writeAtomically(target, value);
    }

    // 以下Path重载仅供原有调用者兼容；跨后端的业务读写应使用上方DocumentKey入口。
    public byte[] read(Path key, int limit) throws IOException {
        return read(documentKey(key), limit);
    }

    public void write(Path key, byte[] value) throws IOException {
        write(documentKey(key), value);
    }

    public boolean exists(Path key) throws IOException {
        return exists(documentKey(key));
    }

    public boolean isDirectory(Path key) throws IOException {
        return isDirectory(documentKey(key));
    }

    public List<String> uuidNames(Path key, String after, int limit) throws IOException {
        return uuidNames(documentKey(key), after, limit);
    }

    public Map<Path, byte[]> readAll(Collection<Path> keys, int limit) throws IOException {
        batchLimit(keys.size(), limit);
        var selected = new LinkedHashMap<DocumentKey, Path>();
        keys.forEach(key -> selected.put(documentKey(key), key));
        var values = readBatch(selected.keySet(), limit);
        var result = new LinkedHashMap<Path, byte[]>();
        selected.forEach((key, path) -> {
            if (values.containsKey(key)) result.put(path, values.get(key));
        });
        return Collections.unmodifiableMap(result);
    }

    public DirectoryStream<Path> entries(Path key, boolean jsonOnly) throws IOException {
        var entries = entries(documentKey(key), jsonOnly);
        return new DirectoryStream<>() {
            @Override
            public Iterator<Path> iterator() {
                var iterator = entries.iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return iterator.hasNext();
                    }

                    @Override
                    public Path next() {
                        return path(iterator.next());
                    }
                };
            }

            @Override
            public void close() throws IOException {
                entries.close();
            }
        };
    }
}
