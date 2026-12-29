package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SourceRef;
import org.ontograph.workbench.MetadataSnapshotValidator;
import org.ontograph.workbench.QueryHistoryMaintenance;
import org.ontograph.workbench.ReachabilityAssets;
import org.ontograph.workbench.LocalAnalysisAssets;
import org.ontograph.workbench.WeightedPathAssets;

import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/**
 * 有界、可核对的离线迁移包；正文按原字节搬运，任何冲突或引用损坏都停止。
 */
public final class MetadataSnapshots {
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());

    private MetadataSnapshots() {
    }

    public record Entry(String key, String graph, long bytes, String sha256) {
    }

    public record Manifest(int format, int metadataVersion, String createdAt, long totalBytes, String digest,
                           List<Entry> entries,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                           List<String> requiredCapabilities) {
        public Manifest(int format, int metadataVersion, String createdAt, long totalBytes, String digest, List<Entry> entries) {
            this(format, metadataVersion, createdAt, totalBytes, digest, entries, List.of());
        }

        public Manifest {
            requiredCapabilities = requiredCapabilities == null ? List.of() : List.copyOf(requiredCapabilities);
        }
    }

    public record Report(int documents, long bytes, String digest, Map<String, Long> documentsByGraph) {
    }

    public record ExpirationResult(String planDigest, Report snapshot, boolean reused) {
    }

    public record ImportReview(Report snapshot, List<String> requiredCapabilities, boolean confirmationRequired) {
    }

    /**
     * 绑定当前快照；confirmedCapabilities是部署方确认，不是程序探测出的节点能力。
     */
    public record ImportApproval(String snapshotDigest, Set<String> confirmedCapabilities) {
        public ImportApproval {
            if (snapshotDigest == null || !snapshotDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("导入确认必须包含64位小写快照摘要");
            }
            confirmedCapabilities = Set.copyOf(Objects.requireNonNull(confirmedCapabilities, "确认能力集合不能为空"));
        }
    }

    public static Report exportFile(Path state, Path bundle, String token) throws IOException {
        try (var permit = MetadataMaintenance.exclusive(state)) {
            MetadataMaintenance.requireFrozen(MetadataMaintenance.fileStatus(state), token);
            var values = readFiles(state);
            validate(values);
            return writeBundle(bundle, values);
        }
    }

    public static Report exportDatabase(MetadataDatabase database, Path bundle, String token) throws IOException {
        var values = database.snapshot(token);
        validate(values);
        return writeBundle(bundle, values);
    }

    public static Report importDatabase(MetadataDatabase database, Path bundle, String token) throws IOException {
        return importDatabase(database, bundle, token, null);
    }

    public static Report importDatabase(MetadataDatabase database, Path bundle, String token, ImportApproval approval)
            throws IOException {
        var values = readBundle(bundle);
        validate(values);
        SnapshotImport.authorize(values, approval);
        if (manifest(values).requiredCapabilities().contains(SourceRef.CAPABILITY)
                && !database.readerFloor().requiredCapabilities().contains(SourceRef.CAPABILITY))
            throw new IOException("导入前须提升目标元数据库的多库读取门槛");
        database.importSnapshot(token, values);
        var actual = database.snapshot(token);
        compare(values, actual);
        return report(actual);
    }

    /**
     * 反向迁移只建立新的冻结状态目录。已有目标仅允许相同快照的幂等重跑。
     */
    public static Report importFile(Path bundle, Path target, String token) throws IOException {
        return importFile(bundle, target, token, null);
    }

    public static Report importFile(Path bundle, Path target, String token, ImportApproval approval) throws IOException {
        MetadataMaintenance.validateToken(token);
        var values = readBundle(bundle);
        validate(values);
        SnapshotImport.authorize(values, approval);
        Path absolute = SnapshotImport.fileTarget(bundle, target);
        try (var output = MetadataMaintenance.exclusive(absolute.getParent())) {
            if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                try (var permit = MetadataMaintenance.exclusive(absolute)) {
                    MetadataMaintenance.requireFrozen(MetadataMaintenance.fileStatus(absolute), token);
                    if (manifest(values).requiredCapabilities().contains(SourceRef.CAPABILITY)
                            && !FileReaderFloor.status(absolute).requiredCapabilities().contains(SourceRef.CAPABILITY))
                        throw new IOException("目标状态缺少多库读取门槛");
                    compare(values, readFiles(absolute));
                    force(absolute.getParent());
                    return report(values);
                }
            }
            Path temporary = privateDirectory(absolute.getParent(), ".metadata-import-");
            try {
                materialize(temporary, values);
                MetadataMaintenance.freezeFile(temporary, token);
                if (manifest(values).requiredCapabilities().contains(SourceRef.CAPABILITY))
                    FileReaderFloor.enable(temporary, token, SourceRef.CAPABILITY);
                if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) throw new IOException("目标状态目录已存在");
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE);
                force(absolute.getParent());
            } finally {
                deleteTree(temporary);
            }
            return report(values);
        }
    }

    public static Report inspect(Path bundle) throws IOException {
        var values = readBundle(bundle);
        validate(values);
        return report(values);
    }

    public static ImportReview reviewImport(Path bundle) throws IOException {
        var values = readBundle(bundle);
        validate(values);
        return SnapshotImport.review(values);
    }

    /**
     * 评估已冻结导出的包；校验与引用分析使用同一批字节，避免先inspect再重读产生内容错配。
     */
    public static MetadataRetention.Report retention(Path bundle, MetadataRetention.Policy policy) throws IOException {
        Objects.requireNonNull(policy, "保留评估策略不能为空");
        var values = readBundle(bundle);
        validate(values);
        return MetadataRetention.assess(values, manifest(values), policy);
    }

    public static QueryHistoryMaintenance.Plan expirationPlan(Path source, Path planFile, int keepLatest,
                                                              String retentionId, String expiredAt) throws IOException {
        return SnapshotExpiration.plan(source, planFile, keepLatest, retentionId, expiredAt);
    }

    public static ExpirationResult expire(Path source, Path planFile, Path target, String expectedDigest)
            throws IOException {
        return SnapshotExpiration.build(source, planFile, target, expectedDigest);
    }

    /**
     * FILE只提供逐文件持久恢复；调用方必须先冻结并停止不兼容应用，不自动解冻。
     */
    public static ExpirationResult expireFile(Path state, Path source, Path planFile, String token,
                                              String planDigest, Set<String> confirmedCapabilities) throws IOException {
        return FileQueryExpiration.apply(state, source, planFile, token, planDigest, confirmedCapabilities);
    }

    /**
     * 只读恢复检查不代替应用时的重新校验，不隐式创建到期凭据或清除标记。
     */
    public static ExpirationRecovery.Review reviewFileExpiration(Path state, Path source, Path planFile,
                                                                 String token, String planDigest) throws IOException {
        return FileQueryExpiration.review(state, source, planFile, token, planDigest);
    }

    public static ExpirationRecovery.Review reviewDatabaseExpiration(MetadataDatabase database, Path source,
                                                                     Path planFile, String token, String planDigest)
            throws IOException {
        MetadataMaintenance.validateToken(token);
        if (database.inTransaction()) throw new IllegalStateException("恢复检查不能嵌入其他元数据事务");
        var prepared = SnapshotExpiration.prepare(source, planFile, planDigest);
        return ExpirationRecovery.assess("DATABASE", planDigest, prepared,
                database.snapshot(token), ExpirationRecovery.Journal.NONE);
    }

    /**
     * 仅用于受控停写窗口；计划确认不证明旧应用已停止，调用方仍须保证部署读取能力。
     */
    public static ExpirationResult expireDatabase(MetadataDatabase database, Path source, Path planFile,
                                                  String token, String planDigest, Set<String> confirmedCapabilities)
            throws IOException {
        MetadataMaintenance.validateToken(token);
        var prepared = SnapshotExpiration.prepare(source, planFile, planDigest);
        var expected = report(prepared.result());
        SnapshotImport.authorize(prepared.result(), new ImportApproval(expected.digest(), confirmedCapabilities));
        boolean reused = database.replaceFrozenSnapshot(token, prepared.source(), prepared.result());
        // 提交后另行回读；响应失联或回读失败均保持冻结，原计划可重跑核对完整结果。
        var actual = database.snapshot(token);
        compare(prepared.result(), actual);
        return new ExpirationResult(planDigest, report(actual), reused);
    }

    static SortedMap<String, byte[]> readFiles(Path root) throws IOException {
        return readFiles(root, false);
    }

    /**
     * 仅恢复入口可跳过已另行核对的标记；普通导出和导入必须拒绝未完成状态。
     */
    static SortedMap<String, byte[]> readFilesForExpiration(Path root) throws IOException {
        return readFiles(root, true);
    }

    private static SortedMap<String, byte[]> readFiles(Path root, boolean expirationRecovery) throws IOException {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("状态或快照数据目录必须为真实目录");
        FileReaderFloor.verify(root);
        if (!expirationRecovery && Files.exists(root.resolve(FileQueryExpiration.MARKER), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("状态存在未完成到期标记，须使用原计划恢复后才能迁移");
        }
        var values = new TreeMap<String, byte[]>();
        long[] total = {0};
        int[] visited = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                if (++visited[0] > SNAPSHOT_DIRECTORY_ENTRIES) throw new IOException("迁移目录条目超过上限");
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (++visited[0] > SNAPSHOT_DIRECTORY_ENTRIES || !attributes.isRegularFile() || attributes.isSymbolicLink())
                    throw new IOException("迁移不接受符号链接、特殊文件或过多目录条目");
                String key = root.relativize(file).toString().replace('\\', '/');
                if (expirationRecovery && key.equals(FileQueryExpiration.MARKER)) return FileVisitResult.CONTINUE;
                if (!key.endsWith(".json") || file.getFileName().toString().startsWith(".mapping-")) {
                    if (key.equals(FileReaderFloor.MARKER) || key.equals(".metadata-frozen") || key.equals(".metadata-maintenance.lock") || key.equals(".metadata.lock")
                            || key.equals(".workbench/.write.lock") || key.equals(".DS_Store") || file.getFileName().toString().startsWith(".mapping-"))
                        return FileVisitResult.CONTINUE;
                    throw new IOException("状态目录含未知文件，须先核实备份：" + key);
                }
                MetadataDatabase.validateKey(key);
                MetadataDocuments.graphKey(key);
                if (attributes.size() > DOCUMENT_BYTES)
                    throw new IOException(MetadataSizeLimits.exceeded("迁移文档 " + key, DOCUMENT_BYTES, attributes.size()));
                if (values.size() >= SNAPSHOT_DOCUMENTS)
                    throw new IOException("迁移文档数量超过上限 " + SNAPSHOT_DOCUMENTS);
                byte[] bytes;
                try (var input = Files.newInputStream(file)) {
                    bytes = input.readNBytes(DOCUMENT_BYTES + 1);
                }
                total[0] += bytes.length;
                MetadataSizeLimits.checkRead(bytes, DOCUMENT_BYTES, "迁移文档 " + key);
                if (total[0] > SNAPSHOT_TOTAL_BYTES)
                    throw new IOException(MetadataSizeLimits.exceeded("迁移快照", SNAPSHOT_TOTAL_BYTES, total[0]));
                values.put(key, bytes);
                return FileVisitResult.CONTINUE;
            }
        });
        return values;
    }

    static void validate(SortedMap<String, byte[]> values) throws IOException {
        checkBudget(values);

        Path temporary = privateDirectory(null, "ontograph-metadata-validate-");
        try {
            materialize(temporary, values);
            MetadataSnapshotValidator.validate(temporary, values.keySet());
        } catch (IllegalArgumentException error) {
            throw new IOException("迁移记录结构或引用不合法", error);
        } finally {
            deleteTree(temporary);
        }
    }

    static void checkBudget(SortedMap<String, byte[]> values) throws IOException {
        if (values.size() > SNAPSHOT_DOCUMENTS)
            throw new IOException("迁移文档数量超过上限 " + SNAPSHOT_DOCUMENTS);
        long total = 0;
        for (var value : values.values()) {
            MetadataSizeLimits.checkRead(value, DOCUMENT_BYTES, "迁移文档");
            total += value.length;
            if (total > SNAPSHOT_TOTAL_BYTES)
                throw new IOException(MetadataSizeLimits.exceeded("迁移快照", SNAPSHOT_TOTAL_BYTES, total));
        }
    }

    static Report writeBundle(Path bundle, SortedMap<String, byte[]> values) throws IOException {
        checkBudget(values);
        Path absolute = bundle.toAbsolutePath().normalize();
        // 同一输出目录中的维护命令先互斥；读完已有目标后重试不能覆盖另一个完整产物。
        try (var output = MetadataMaintenance.exclusive(absolute.getParent())) {
            if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("迁移包目标已存在，不覆盖原备份");
            }
            Path temporary = privateDirectory(absolute.getParent(), ".metadata-export-");
            try {
                Path data = Files.createDirectory(temporary.resolve("data"));
                materialize(data, values);
                var manifest = manifest(values);
                byte[] encoded = JSON.writeValueAsBytes(manifest);
                MetadataSizeLimits.checkRead(encoded, SNAPSHOT_MANIFEST_BYTES, "迁移清单");
                MappingStore.writeAtomically(temporary.resolve("manifest.json"), encoded);
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE);
                force(absolute.getParent());
                return report(values);
            } finally {
                deleteTree(temporary);
            }
        }
    }

    static SortedMap<String, byte[]> readBundle(Path bundle) throws IOException {
        Path path = bundle.resolve("manifest.json");
        if (Files.isSymbolicLink(bundle) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > SNAPSHOT_MANIFEST_BYTES)
            throw new IOException("迁移清单缺失或不合法");
        Manifest expected;
        try (var input = Files.newInputStream(path)) {
            byte[] encoded = input.readNBytes(SNAPSHOT_MANIFEST_BYTES + 1);
            MetadataSizeLimits.checkRead(encoded, SNAPSHOT_MANIFEST_BYTES, "迁移清单");
            expected = JSON.readValue(encoded, Manifest.class);
        }
        if (expected == null || (expected.format() != 1 && expected.format() != 2) || expected.metadataVersion() != 2
                || expected.entries() == null || expected.entries().size() > SNAPSHOT_DOCUMENTS)
            throw new IOException("迁移清单格式或版本不兼容");
        var values = readFiles(bundle.resolve("data"));
        var actual = manifest(values);
        // 格式1继续读取旧包（含上一批生成的凭据包）；格式2必须显式声明且匹配已识别的读取能力。
        if (expected.format() == 1 && !expected.requiredCapabilities().isEmpty()
                || expected.format() == 2 && (actual.requiredCapabilities().isEmpty()
                || !expected.requiredCapabilities().equals(actual.requiredCapabilities()))) {
            throw new IOException("迁移包要求的读取能力缺失、未知或与正文不一致");
        }
        if (expected.totalBytes() != actual.totalBytes() || !Objects.equals(expected.digest(), actual.digest()) || !expected.entries().equals(actual.entries()))
            throw new IOException("迁移清单、文件数量或内容摘要不一致");
        return values;
    }

    // 新位置可能仅出现在历史、冻结模型、未命名的逻辑草稿或查询资产中。
    private static boolean hasSource(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || !node.isContainerNode()) return false;
        if (node.path("catalog").isTextual() && node.path("database").isTextual()
                && (node.path("properties").isObject() || node.path("details").isObject())) return true;
        for (var child : node) if (hasSource(child)) return true;
        return false;
    }

    static Manifest manifest(SortedMap<String, byte[]> values) throws IOException {
        var entries = new ArrayList<Entry>();
        long total = 0;
        for (var entry : values.entrySet()) {
            total += entry.getValue().length;
            entries.add(new Entry(entry.getKey(), MetadataDocuments.graphKey(entry.getKey()), entry.getValue().length, hash(entry.getValue())));
        }
        var required = new TreeSet<String>();
        for (var entry : values.entrySet()) {
            String key = entry.getKey();
            var node = JSON.readTree(entry.getValue());
            if (hasSource(node)) required.add(SourceRef.CAPABILITY);
            if (key.startsWith(".workbench/query-history/") || key.startsWith(".workbench/queries/")) {
                if (node != null && node.has("expired")) {
                    required.add(QueryHistoryMaintenance.CAPABILITY);
                }
                for (var parameter : node.path("value").path("content").path("parameters")) {
                    if ("REACHABILITY_OPTIONS".equals(parameter.path("type").asText()))
                        required.add(ReachabilityAssets.CAPABILITY);
                    if (Set.of("JACCARD_OPTIONS", "CYCLE_OPTIONS").contains(parameter.path("type").asText()))
                        required.add(LocalAnalysisAssets.CAPABILITY);
                    if ("WEIGHTED_PATH_OPTIONS".equals(parameter.path("type").asText()))
                        required.add(WeightedPathAssets.CAPABILITY);
                }
            } else if (key.startsWith(".workbench/dashboards/") || key.startsWith(".workbench/boards/")) {
                for (var card : node.path("content").path("cards")) {
                    var parameters = JSON.readTree(card.path("parameters").asText());
                    for (var value : parameters)
                        if (value.isObject()) {
                            if (value.has("pairs") || value.has("vertices")) required.add(LocalAnalysisAssets.CAPABILITY);
                            else if (value.has("weightProperty")) required.add(WeightedPathAssets.CAPABILITY);
                            else required.add(ReachabilityAssets.CAPABILITY);
                        }
                }
            }
        }
        byte[] content = JSON.writeValueAsBytes(entries);
        return new Manifest(required.isEmpty() ? 1 : 2, 2, Instant.now().toString(), total, hash(content),
                List.copyOf(entries), List.copyOf(required));
    }

    static Report report(SortedMap<String, byte[]> values) throws IOException {
        var manifest = manifest(values);
        var counts = new TreeMap<String, Long>();
        manifest.entries().forEach(entry -> counts.merge(entry.graph(), 1L, Long::sum));
        return new Report(values.size(), manifest.totalBytes(), manifest.digest(), Collections.unmodifiableMap(counts));
    }

    static void compare(SortedMap<String, byte[]> expected, SortedMap<String, byte[]> actual) throws IOException {
        if (!expected.keySet().equals(actual.keySet())) throw new IOException("迁移前后文档集合不一致");
        for (String key : expected.keySet())
            if (!Arrays.equals(expected.get(key), actual.get(key))) throw new IOException("迁移前后内容不一致：" + key);
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM缺少SHA-256", error);
        }
    }

    private static void materialize(Path root, SortedMap<String, byte[]> values) throws IOException {
        for (var entry : values.entrySet()) {
            MetadataDatabase.validateKey(entry.getKey());
            Path file = root.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            MappingStore.writeAtomically(file, entry.getValue());
        }
    }

    private static Path privateDirectory(Path parent, String prefix) throws IOException {
        var attributes = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        return parent == null ? Files.createTempDirectory(prefix, attributes) : Files.createTempDirectory(parent, prefix, attributes);
    }

    private static void force(Path path) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
