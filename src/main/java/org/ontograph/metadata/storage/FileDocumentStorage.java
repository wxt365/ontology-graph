package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.*;

/**
 * FILE后端独占物理路径和落盘细节，正文保持原始字节。
 */
final class FileDocumentStorage implements DocumentStorage {
    private final Path root;

    FileDocumentStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
        FileReaderFloor.verify(this.root);
    }

    private Path path(DocumentKey key) {
        return root.resolve(key.value());
    }

    @Override
    public byte[] read(DocumentKey key, int limit) throws IOException {
        FileReaderFloor.verify(root);
        try (var input = Files.newInputStream(path(key))) {
            byte[] bytes = input.readNBytes(limit + 1);
            MetadataSizeLimits.checkRead(bytes, limit, "元数据文档");
            return bytes;
        } catch (NoSuchFileException error) {
            return null;
        }
    }

    @Override
    public void write(DocumentKey key, byte[] value) throws IOException {
        FileReaderFloor.verify(root);
        writeAtomically(path(key), value);
    }

    @Override
    public Map<DocumentKey, byte[]> readBatch(Collection<DocumentKey> keys, int limit) throws IOException {
        var result = new LinkedHashMap<DocumentKey, byte[]>();
        for (var key : keys) {
            var value = read(key, limit);
            if (value != null) result.put(key, value);
        }
        return result;
    }

    // FILE无法借助数据库索引，遍历目录时只保留当前页最小的limit项，避免把全部标识存入内存。
    @Override
    public List<String> uuidNames(DocumentKey folder, String after, int limit) throws IOException {
        FileReaderFloor.verify(root);
        var names = new TreeSet<String>();
        if (exists(folder)) try (var files = entries(folder, true)) {
            for (var file : files) {
                String name = file.name();
                name = name.substring(0, name.length() - 5);
                try {
                    org.ontograph.metadata.SchemaPublication.validateId(name);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                if (after == null || name.compareTo(after) > 0) {
                    names.add(name);
                    if (names.size() > limit) names.pollLast();
                }
            }
        }
        return List.copyOf(names);
    }

    @Override
    public List<String> graphNames(GraphListing listing, String after, int limit) throws IOException {
        FileReaderFloor.verify(root);
        var names = new TreeSet<String>();
        if (listing == GraphListing.PUBLISHED) graphNames(DocumentKey.ROOT, after, limit, names);
        else {
            if (listing == GraphListing.WORKBENCH)
                graphNames(new DocumentKey(".workbench/drafts"), after, limit, names);
            graphNames(new DocumentKey(".workbench/dashboards"), after, limit, names);
            var boards = new DocumentKey(".workbench/boards");
            if (exists(boards)) try (var folders = entries(boards, false)) {
                for (var folder : folders) {
                    String name = folder.name();
                    try {
                        new GraphName(name);
                    } catch (IllegalArgumentException ignored) {
                        continue;
                    }
                    if (isDirectory(folder) && (after == null || name.compareTo(after) > 0) && !uuidNames(folder, null, 1).isEmpty()) {
                        names.add(name);
                        if (names.size() > limit) names.pollLast();
                    }
                }
            }
        }
        return List.copyOf(names);
    }

    private void graphNames(DocumentKey folder, String after, int limit, NavigableSet<String> result) throws IOException {
        if (!exists(folder)) return;
        try (var files = entries(folder, true)) {
            for (var file : files) {
                String name = file.name().substring(0, file.name().length() - 5);
                if (!name.matches("[a-z][a-z0-9-]{0,63}") || after != null && name.compareTo(after) <= 0) continue;
                result.add(name);
                if (result.size() > limit) result.pollLast();
            }
        }
    }

    @Override
    public boolean exists(DocumentKey key) {
        FileReaderFloor.verify(root);
        return Files.exists(path(key));
    }

    @Override
    public boolean isDirectory(DocumentKey key) {
        FileReaderFloor.verify(root);
        return Files.isDirectory(path(key));
    }

    /**
     * 目录流按需读取且只能消费一次；关闭后即使迭代器预取过条目，也不能继续向调用方输出。
     */
    @Override
    public Entries entries(DocumentKey folder, boolean jsonOnly) throws IOException {
        FileReaderFloor.verify(root);
        var stream = jsonOnly ? Files.newDirectoryStream(path(folder), "*.json") : Files.newDirectoryStream(path(folder));
        return new Entries() {
            boolean closed, iterated;

            @Override
            public Iterator<DocumentKey> iterator() {
                if (closed || iterated) throw new IllegalStateException("元数据目录只能遍历一次");
                iterated = true;
                var files = stream.iterator();
                return new Iterator<>() {
                    DocumentKey next;

                    @Override
                    public boolean hasNext() {
                        while (!closed && next == null && files.hasNext()) {
                            try {
                                next = folder.child(files.next().getFileName().toString());
                            } catch (IllegalArgumentException ignored) { /* 非法文件名不是元数据文档。 */ }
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
            public void close() throws IOException {
                closed = true;
                stream.close();
            }
        };
    }

    @Override
    public void createDirectories(DocumentKey key) throws IOException {
        FileReaderFloor.verify(root);
        Path target = path(key);
        Files.createDirectories(target);
        for (Path parent = target.getParent(); parent != null && parent.startsWith(root); parent = parent.getParent())
            forceDirectory(parent);
    }
    /** 临时文件与目标同目录，先强制写盘再原子替换，最后同步目录项；异常只清理本次临时文件。 */
    /**
     * 同目录临时文件写入并强制落盘后原子替换，最后同步目录项。
     */

    static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".mapping-", ".json");
        try {
            try (var channel = FileChannel.open(temporary, WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(target.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void forceDirectory(Path path) throws IOException {
        try (var channel = FileChannel.open(path, READ)) {
            channel.force(true);
        }
    }

    @Override
    public boolean shared() {
        return false;
    }

    @Override
    public boolean inTransaction() {
        return false;
    }

    // FILE没有数据库事务；不能在这里声称多个文档写入失败后能够整体回滚。
    @Override
    public <T> T transaction(Collection<String> graphs, Work<T> work) throws IOException, java.sql.SQLException {
        return work.run();
    }

    @Override
    public <T> T transactionIo(Collection<String> graphs, IoWork<T> work) throws IOException {
        return work.run();
    }
}
