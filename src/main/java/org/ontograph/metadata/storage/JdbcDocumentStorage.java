package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.util.*;

/**
 * JDBC后端仅使用相对键；批读、索引分页和事务复用原数据库实现。
 */
final class JdbcDocumentStorage implements DocumentStorage {
    private final MetadataDatabase database;

    JdbcDocumentStorage(MetadataDatabase database) {
        this.database = Objects.requireNonNull(database);
    }

    @Override
    public byte[] read(DocumentKey key, int limit) throws IOException {
        return database.read(key.value(), limit);
    }

    @Override
    public void write(DocumentKey key, byte[] value) throws IOException {
        database.write(key.graph(), key.value(), value);
    }
    // 数据库结果集顺序未作承诺，因此显式按调用方的键顺序重建结果，保证与FILE合同一致。
    // JDBC结果集顺序不作保证，返回前按调用方键顺序重建，保持FILE/JDBC合同一致。

    @Override
    public Map<DocumentKey, byte[]> readBatch(Collection<DocumentKey> keys, int limit) throws IOException {
        var values = database.readAll(keys.stream().map(DocumentKey::value).toList(), limit);
        var result = new LinkedHashMap<DocumentKey, byte[]>();
        for (var key : keys) if (values.containsKey(key.value())) result.put(key, values.get(key.value()));
        return result;
    }

    @Override
    public List<String> uuidNames(DocumentKey key, String after, int limit) throws IOException {
        return database.uuidKeys(key.value(), after, limit).stream().map(name -> name.substring(name.lastIndexOf('/') + 1, name.length() - 5)).toList();
    }

    @Override
    public List<String> graphNames(GraphListing listing, String after, int limit) throws IOException {
        return database.graphNames(MetadataDatabase.GraphListing.valueOf(listing.name()), after, limit);
    }

    @Override
    public boolean exists(DocumentKey key) throws IOException {
        return !key.value().isEmpty() && database.exists(key.value()) || !database.children(key.value(), null, 1).isEmpty();
    }

    // 数据库不保存空目录；存在子键才视为命名空间，不能据此推断磁盘上有实际目录。
    @Override
    public boolean isDirectory(DocumentKey key) throws IOException {
        return !database.children(key.value(), null, 1).isEmpty();
    }

    /**
     * 兼容目录遍历时按键游标分批取名，不在迭代器生命周期中占用一条数据库连接。
     */
    @Override
    public Entries entries(DocumentKey key, boolean jsonOnly) {
        return new Entries() {
            boolean closed, iterated;

            @Override
            public Iterator<DocumentKey> iterator() {
                if (closed || iterated) throw new IllegalStateException("元数据目录只能遍历一次");
                iterated = true;
                return new Iterator<>() {
                    Iterator<String> page = Collections.emptyIterator();
                    String after;
                    DocumentKey next;
                    boolean ended;

                    @Override
                    public boolean hasNext() {
                        while (!closed && next == null && !ended) {
                            if (!page.hasNext()) {
                                try {
                                    var names = database.children(key.value(), after, 256);
                                    if (names.isEmpty()) {
                                        ended = true;
                                        break;
                                    }
                                    after = names.getLast();
                                    page = names.iterator();
                                } catch (IOException error) {
                                    throw new DirectoryIteratorException(error);
                                }
                            }
                            String name = page.next();
                            if (!jsonOnly || name.endsWith(".json")) next = key.child(name);
                        }
                        return !closed && next != null;
                    }

                    @Override
                    public DocumentKey next() {
                        if (!hasNext()) throw new NoSuchElementException();
                        var value = next;
                        next = null;
                        return value;
                    }
                };
            }

            @Override
            public void close() {
                closed = true;
            }
        };
    }

    @Override
    public void createDirectories(DocumentKey key) { /* 数据库的命名空间不创建本地目录。 */ }

    @Override
    public boolean shared() {
        return true;
    }

    @Override
    public boolean inTransaction() {
        return database.inTransaction();
    }

    @Override
    public <T> T transaction(Collection<String> graphs, Work<T> work) throws IOException, java.sql.SQLException {
        return database.transaction(graphs, work::run);
    }

    @Override
    public <T> T transactionIo(Collection<String> graphs, IoWork<T> work) throws IOException {
        return database.transactionIo(graphs, work::run);
    }
}
