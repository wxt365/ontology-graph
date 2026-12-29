package org.ontograph.analysis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;

import static java.nio.file.StandardOpenOption.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 节点独占持久作业目录。记录与结果分开提交，成功标记永远晚于完整结果页。 */
public final class AnalysisStore implements AutoCloseable {
    private static final Set<Path> PROCESS_OWNERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private boolean closed;
    // 独立作业目录不随 FILE/共享库快照迁移。首份带位置的输入落盘前，先阻止旧执行器打开它。
    private static final byte[] ORIGINAL = "ontograph-analysis-v1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] QUALIFIED = "ontograph-analysis-v2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private boolean qualified;
    /** 固定格式护栏，避免损坏文件触发无限读取；不随实例运行额度降低而误判历史。 */
    private static final int RECORD_BYTES = 4 * 1024 * 1024;
    private static final int PAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGES = 16384;
    private static final int MAX_RECORDS = 10000;
    /** 写入和恢复共用目录条目上限，包含目录、删除凭据及原子写入的临时文件。 */
    private static final int MAX_ENTRIES = 8 * (MAX_RECORDS + MAX_PAGES);
    private static final java.util.regex.Pattern TEMPORARY = java.util.regex.Pattern.compile(
            "\\.tmp-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private final int entryLimit;
    private int entries;
    // 节点独占目录，启动时重建有序索引，运行中只在实际发布和删除时更新。
    private final NavigableSet<String> retained = new TreeSet<>();
    private record Envelope(int format, String digest, AnalysisJob.Record value) {}
    private final Path root;
    private final ObjectMapper json;
    private final AnalysisProperties limits;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private long diskBytes;

    /** 服务启动前排除连一页结果都无法落盘的磁盘配置。 */
    static void validateCapacity(AnalysisProperties limits) {
        if (limits.maxDiskBytes().toBytes() <= reservedBytes(limits))
            throw new IllegalArgumentException("graph.analysis.max-disk-bytes 必须大于终态记录预留 "
                    + reservedBytes(limits) + " 字节");
    }

    private static long reservedBytes(AnalysisProperties limits) {
        return (long) RECORD_BYTES * (limits.workers() + 1);
    }

    public AnalysisStore(Path root, ObjectMapper source, AnalysisProperties limits) throws IOException {
        this(root, source, limits, MAX_ENTRIES);
    }

    AnalysisStore(Path root, ObjectMapper source, AnalysisProperties limits, int entryLimit) throws IOException {
        this.entryLimit = entryLimit;
        Path requested = root.toAbsolutePath().normalize();
        Files.createDirectories(requested);
        if (Files.isSymbolicLink(requested)) throw new IOException("图分析根目录不接受符号链接");
        // macOS的/var等系统目录本身是别名；解析真实根后，内部文件均禁止符号链接。
        this.root = requested.toRealPath();
        this.json = Schema.strictMapper(source).enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.limits = limits;
        if (!PROCESS_OWNERS.add(this.root)) throw new IOException("图分析目录已被本进程其他实例使用");
        try {
            lockChannel = FileChannel.open(this.root.resolve(".owner.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException error) { PROCESS_OWNERS.remove(this.root); throw error; }
        FileLock acquired;
        try {
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("图分析目录已被其他进程使用");
        } catch (IOException | RuntimeException error) {
            lockChannel.close(); PROCESS_OWNERS.remove(this.root); throw error;
        }
        lock = acquired;
        try {
            Path format = this.root.resolve(".format");
            if (Files.exists(format, NOFOLLOW_LINKS)) {
                byte[] marker = read(format, 32);
                qualified = Arrays.equals(marker, QUALIFIED);
                if (!qualified && !Arrays.equals(marker, ORIGINAL))
                    throw new IOException("图分析状态格式不兼容");
            } else {
                try (var files = Files.newDirectoryStream(this.root)) {
                    for (var file : files) if (!file.getFileName().toString().equals(".owner.lock"))
                        throw new IOException("分析目录缺少格式标记但已有数据，须先核实备份");
                }
                write(format, ORIGINAL);
            }
            recover();
        } catch (IOException | RuntimeException error) {
            lock.release(); lockChannel.close(); PROCESS_OWNERS.remove(this.root); throw error;
        }
    }

    private Path directory(String id) {
        SchemaPublication.validateId(id);
        Path result = root.resolve(id);
        if (Files.exists(result, NOFOLLOW_LINKS) && !Files.isDirectory(result, NOFOLLOW_LINKS))
            throw new AnalysisFailure(500, "ANALYSIS_STORAGE", "作业目录类型不合法");
        return result;
    }

    public AnalysisJob.Record find(String id) throws IOException {
        byte[] snapshot;
        synchronized (this) {
            if (closed) throw new IOException("分析目录锁已释放");
            Path file = directory(id).resolve("record.json");
            if (!Files.exists(file, NOFOLLOW_LINKS)) return null;
            snapshot = read(file, RECORD_BYTES);
        }
        // 记录按文件原子替换。解码和摘要校验只访问本次读取的字节，允许其他请求同时读写。
        var envelope = json.readValue(snapshot, Envelope.class);
        if (envelope == null || envelope.format() != AnalysisJob.FORMAT || envelope.value() == null
                || !WccEngine.hash(json.writeValueAsBytes(envelope.value())).equals(envelope.digest()))
            throw new IOException("图分析作业记录摘要不一致");
        var value = envelope.value();
        validate(value, id);
        return value;
    }

    public synchronized void save(AnalysisJob.Record value) throws IOException {
        validate(value, value.id());
        if (!qualified && value.schema().qualified()) {
            write(root.resolve(".format"), QUALIFIED);
            qualified = true;
        }
        byte[] bytes = json.writeValueAsBytes(new Envelope(AnalysisJob.FORMAT,
                WccEngine.hash(json.writeValueAsBytes(value)), value));
        AnalysisFailure.limit("JOB_RECORD_BYTES", RECORD_BYTES, bytes.length);
        Path folder = directory(value.id());
        Path record = folder.resolve("record.json");
        boolean create = Files.notExists(folder, NOFOLLOW_LINKS);
        if (create) {
            AnalysisFailure.limit("JOBS", limits.maxJobs(), retained.size() + 1L);
            // 提前检查新目录、初始记录和后续替换/删除所需的一个临时条目。
            checkEntries(3);
            // 新接收的作业不能消耗已有运行任务的终态写入预留。
            checkDisk(bytes.length + reservedBytes(limits));
            Files.createDirectory(folder);
            entries++;
        }
        try {
            if (create) force(root);
            write(record, bytes);
            retained.add(value.id());
        } catch (IOException | RuntimeException error) {
            // 原子替换可能已经完成。只清理由本次创建、确认没有发布记录的空目录。
            if (Files.isRegularFile(record, NOFOLLOW_LINKS)) retained.add(value.id());
            else if (create && Files.notExists(record, NOFOLLOW_LINKS)) {
                try {
                    Files.delete(folder);
                    entries--;
                    force(root);
                } catch (IOException cleanup) {
                    error.addSuppressed(cleanup);
                }
            }
            throw error;
        }
    }

    synchronized int size() { return retained.size(); }

    public synchronized List<String> ids() { return List.copyOf(retained); }

    synchronized List<String> idsAfter(String after, int count) {
        var tail = after == null ? retained : retained.tailSet(after, false);
        return tail.stream().limit(count).toList();
    }

    private void checkEntries(int additional) {
        AnalysisFailure.limit("DIRECTORY_ENTRIES", entryLimit, (long) entries + additional);
    }

    private void checkDisk(long additional) {
        AnalysisFailure.limit("DISK_BYTES", limits.maxDiskBytes().toBytes(), diskBytes + additional);
    }

    public synchronized long diskBytes() { return diskBytes; }

    public AnalysisJob.ResultInfo results(String id, WccEngine.Result result, String mappingDigest,
                                          AnalysisRun run) throws IOException, java.sql.SQLException {
        var pages = new ArrayList<AnalysisJob.PageInfo>();
        if (!result.rows().isEmpty()) run.allocate(2L * PAGE_BYTES + 2L * limits.maxRowBytes().toBytes());
        long bytes = 0;
        int offset = 0;
        while (offset < result.rows().size()) {
            run.check();
            // 逐行编码，不能先序列化1000个宽身份再判断是否超过2MiB。
            var buffer = new java.io.ByteArrayOutputStream();
            buffer.write('[');
            int end = offset;
            while (end < result.rows().size() && end - offset < limits.pageRows()) {
                run.check();
                byte[] row = json.writeValueAsBytes(result.rows().get(end).values());
                AnalysisFailure.limit("ROW_BYTES", limits.maxRowBytes().toBytes(), row.length);
                int separator = end == offset ? 0 : 1;
                if (buffer.size() + separator + row.length + 1L > PAGE_BYTES && end > offset) break;
                AnalysisFailure.limit("RESULT_PAGE_BYTES", PAGE_BYTES, buffer.size() + separator + row.length + 1L);
                if (separator != 0) buffer.write(',');
                buffer.write(row); end++;
            }
            buffer.write(']');
            byte[] value = buffer.toByteArray();
            AnalysisFailure.limit("RESULT_PAGES", MAX_PAGES, pages.size() + 1L);
            AnalysisFailure.limit("RESULT_BYTES", limits.maxResultBytes().toBytes(), bytes + value.length);
            int page = pages.size();
            synchronized (this) {
                // 为活动作业终态记录留出空间，结果不能耗尽失败/取消状态的落盘余量。
                checkEntries(2);
                checkDisk(value.length + reservedBytes(limits));
                write(directory(id).resolve("page-" + page + ".json"), value);
            }
            pages.add(new AnalysisJob.PageInfo(page, end - offset, value.length, WccEngine.hash(value)));
            bytes += value.length; offset = end;
        }
        run.check();
        return new AnalysisJob.ResultInfo(result.rows().size(), result.components(), bytes, limits.pageRows(), pages,
                result.inputDigest(), mappingDigest, AnalysisJob.CONSISTENCY);
    }

    // 成功结果页不可变，调用方在分页期间保证同一作业不被清理。
    public AnalysisJob.Page page(AnalysisJob.Record job, String after, int limit) throws IOException {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("结果limit必须为1..1000");
        if (job.state() == AnalysisJob.State.EXPIRED) throw new AnalysisFailure(410, "ANALYSIS_EXPIRED", "作业结果已到期");
        if (job.state() != AnalysisJob.State.SUCCEEDED || job.result() == null)
            throw new AnalysisFailure(409, "ANALYSIS_RESULT_NOT_READY", "作业尚未成功，不提供部分结果");
        var info = job.result();
        long offset = decodeCursor(job, after);
        var rows = new ArrayList<List<Object>>();
        long start = 0;
        long responseBytes = 2;
        boolean full = false;
        for (var page : info.pages()) {
            if (rows.size() == limit || full) break;
            long end = start + page.rows();
            if (end > offset) {
                byte[] bytes = read(directory(job.id()).resolve("page-" + page.index() + ".json"), PAGE_BYTES);
                if (bytes.length != page.bytes() || !WccEngine.hash(bytes).equals(page.digest()))
                    throw new IOException("图分析结果页摘要不一致");
                List<List<Object>> values = json.readValue(bytes, new TypeReference<>() {});
                if (values.size() != page.rows()) throw new IOException("图分析结果页行数不一致");
                for (int i = (int) Math.max(0, offset - start); i < values.size() && rows.size() < limit; i++) {
                    var row = values.get(i);
                    if (row.size() != 3 || !(row.get(0) instanceof String) || !(row.get(1) instanceof String)
                            || !(row.get(2) instanceof Number n) || n.longValue() < 1)
                        throw new IOException("图分析结果行格式损坏");
                    long rowBytes = json.writeValueAsBytes(row).length + 1L;
                    if (responseBytes + rowBytes > PAGE_BYTES && !rows.isEmpty()) { full = true; break; }
                    AnalysisFailure.limit("RESULT_PAGE_BYTES", PAGE_BYTES, responseBytes + rowBytes);
                    rows.add(List.of(row.get(0), row.get(1), ((Number) row.get(2)).longValue()));
                    responseBytes += rowBytes;
                }
            }
            start = end;
        }
        long next = offset + rows.size();
        if (next < info.rows() && rows.isEmpty()) throw new IOException("图分析结果不完整");
        return new AnalysisJob.Page(AnalysisJob.COLUMNS, rows, next < info.rows() ? cursor(job, next) : null,
                info.inputDigest(), job.projection().mappingVersion());
    }

    public synchronized void discardResults(String id) throws IOException {
        Path folder = directory(id);
        if (!Files.exists(folder, NOFOLLOW_LINKS)) return;
        try (var files = Files.newDirectoryStream(folder)) {
            for (var path : files) {
                String name = path.getFileName().toString();
                if (name.matches("page-[0-9]+\\.json") || TEMPORARY.matcher(name).matches()) deleteFile(path);
                else if (!name.equals("record.json")) throw new IOException("作业目录含未知文件");
            }
        }
        force(folder);
    }

    /** 删除凭据保留少量归属摘要，避免删除后重试旧PUT悄悄再执行同一ID。 */
    private record Deleted(String graph, String subjectHash) {}

    public synchronized boolean deleted(String id, String graph, String subject) throws IOException {
        SchemaPublication.validateId(id);
        Path proof = root.resolve(".deleted-" + id);
        if (!Files.exists(proof, NOFOLLOW_LINKS)) return false;
        var value = json.readValue(read(proof, 1024), Deleted.class);
        if (!graph.equals(value.graph()) || !subjectHash(subject).equals(value.subjectHash()))
            throw new AnalysisFailure(404, "ANALYSIS_NOT_FOUND", "作业不存在或不属于当前主体和图");
        return true;
    }

    private String subjectHash(String subject) {
        return WccEngine.hash(subject.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public synchronized void delete(String id) throws IOException {
        var record = find(id);
        if (record != null && !deleted(id, record.graph(), record.subject()))
            write(root.resolve(".deleted-" + id), json.writeValueAsBytes(new Deleted(record.graph(), subjectHash(record.subject()))));
        discardResults(id);
        Path folder = directory(id);
        deleteFile(folder.resolve("record.json"));
        retained.remove(id);
        if (Files.deleteIfExists(folder)) entries--;
        force(root);
    }

    private void recover() throws IOException {
        // 启动时先核对实际磁盘占用，包括临时文件；不相信上次进程的内存计数。
        diskBytes = 0;
        var temporary = new ArrayList<Path>();
        try (var paths = Files.walk(root)) {
            var iterator = paths.iterator();
            entries = 0;
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (++entries > entryLimit) throw new IOException("分析状态目录条目过多");
                var attr = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attr.isSymbolicLink() || !attr.isRegularFile() && !attr.isDirectory()) throw new IOException("分析目录含特殊文件");
                if (attr.isRegularFile()) {
                    diskBytes += attr.size();
                    // 只认本格式在根或直接作业目录下生成的临时文件，不删除未知文件。
                    Path parent = path.getParent();
                    if ((root.equals(parent) || root.equals(parent.getParent())
                            && retained.contains(parent.getFileName().toString()))
                            && TEMPORARY.matcher(path.getFileName().toString()).matches())
                        temporary.add(path);
                }
                if (root.equals(path.getParent()) && !path.getFileName().toString().startsWith(".")) {
                    String id = path.getFileName().toString();
                    SchemaPublication.validateId(id);
                    if (!attr.isDirectory()) throw new IOException("图分析目录含未知文件");
                    retained.add(id);
                    if (retained.size() > MAX_RECORDS) throw new IOException("图分析持久作业数超过结构护栏");
                }
            }
        }
        // 原子移动前崩溃时，遗留的临时文件不能挤占恢复写入预留位。
        for (var path : temporary) deleteFile(path);
        for (String id : ids()) {
            var value = find(id);
            if (value == null || deleted(id, value.graph(), value.subject())) { delete(id); continue; }
            if (!value.state().terminal()) {
                discardResults(id);
                value = new AnalysisJob.Record(value.format(), value.id(), value.graph(), value.ownerNode(), value.ownerInstance(),
                        value.subject(), value.projection(), value.schema(), value.submittedAt(), Instant.now().toString(),
                        Instant.now().plusMillis(limits.retentionMs()).toString(), AnalysisJob.State.INTERRUPTED, value.progress(),
                        new AnalysisJob.Failure("PROCESS_INTERRUPTED", null, null, null), null);
                save(value);
            }
            if (value.state() != AnalysisJob.State.SUCCEEDED) discardResults(id);
        }
    }

    private void validate(AnalysisJob.Record value, String id) throws IOException {
        try {
            if (value == null || value.format() != AnalysisJob.FORMAT || !id.equals(value.id()) || value.state() == null
                    || value.progress() == null || value.projection() == null || value.schema() == null
                    || value.subject() == null || value.subject().isBlank() || value.subject().length() > 1024
                    || value.ownerNode() == null || !value.ownerNode().matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException();
            MappingStore.validateGraph(value.graph()); SchemaPublication.validateId(value.ownerInstance());
            Schema.validate(value.schema()); Instant.parse(value.submittedAt()); Instant.parse(value.updatedAt());
            if (value.expiresAt() != null) Instant.parse(value.expiresAt());
            if (value.state() == AnalysisJob.State.SUCCEEDED) {
                var result = value.result();
                if (result == null || result.rows() < 0 || result.components() < 0 || result.components() > result.rows()
                        || result.pages().size() > MAX_PAGES || !result.inputDigest().matches("v1:[0-9a-f]{64}")
                        || !result.mappingDigest().matches("[0-9a-f]{64}") || !AnalysisJob.CONSISTENCY.equals(result.consistency()))
                    throw new IllegalArgumentException();
                long rows = 0, bytes = 0;
                for (int i = 0; i < result.pages().size(); i++) {
                    var page = result.pages().get(i);
                    if (page.index() != i || page.rows() < 1 || page.rows() > 1000 || page.bytes() < 1 || page.bytes() > PAGE_BYTES
                            || !page.digest().matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
                    rows += page.rows(); bytes += page.bytes();
                }
                if (rows != result.rows() || bytes != result.bytes()) throw new IllegalArgumentException();
            } else if (value.result() != null) throw new IllegalArgumentException();
        } catch (RuntimeException error) { throw new IOException("图分析持久作业格式损坏", error); }
    }

    private long decodeCursor(AnalysisJob.Record job, String after) {
        if (after == null) return 0;
        try {
            if (after.length() > 256) throw new IllegalArgumentException();
            String raw = new String(Base64.getUrlDecoder().decode(after), java.nio.charset.StandardCharsets.UTF_8);
            String prefix = job.id() + ":" + job.result().inputDigest() + ":";
            if (!raw.startsWith(prefix)) throw new IllegalArgumentException();
            String number = raw.substring(prefix.length());
            if (!number.matches("0|[1-9][0-9]*")) throw new IllegalArgumentException();
            long offset = Long.parseLong(number);
            if (offset < 0 || offset >= job.result().rows() || !cursor(job, offset).equals(after)) throw new IllegalArgumentException();
            return offset;
        } catch (RuntimeException error) { throw new IllegalArgumentException("结果游标与作业或输入摘要不匹配"); }
    }

    private String cursor(AnalysisJob.Record job, long offset) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((job.id() + ":" + job.result().inputDigest() + ":" + offset)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private byte[] read(Path path, int max) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("分析文件缺失或类型不合法");
        try (var input = Files.newInputStream(path, READ, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(max + 1);
            if (bytes.length > max) throw new IOException("分析文件超过格式读取上限");
            return bytes;
        }
    }

    private void write(Path path, byte[] bytes) throws IOException {
        if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS))
            throw new IOException("分析文件写入目标不是普通文件");
        boolean replacing = Files.exists(path, NOFOLLOW_LINKS);
        long old = replacing ? Files.size(path) : 0;
        checkEntries(1);
        checkDisk(bytes.length);
        Path temporary = path.resolveSibling(".tmp-" + UUID.randomUUID());
        boolean moved = false;
        try {
            try (var channel = FileChannel.open(temporary, CREATE_NEW, WRITE, NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
            if (!replacing) entries++;
            diskBytes += bytes.length - old;
            force(path.getParent());
        } finally {
            if (!moved) Files.deleteIfExists(temporary);
        }
    }

    private void deleteFile(Path path) throws IOException {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("删除分析产物时发现特殊文件");
        long size = Files.size(path);
        Files.delete(path); diskBytes -= size; entries--;
    }

    private static void force(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ)) { channel.force(true); }
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try { lock.release(); lockChannel.close(); }
        finally { PROCESS_OWNERS.remove(root); }
    }
}
