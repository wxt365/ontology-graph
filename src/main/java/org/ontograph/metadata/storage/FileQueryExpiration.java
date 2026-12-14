package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.SortedMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;

/**
 * 冻结FILE状态的逐文件到期与前向恢复；恢复标记未清除时不能解冻。
 */
final class FileQueryExpiration {
    static final String MARKER = ".query-expiration-pending";
    private static final int MAX_MARKER_BYTES = 4096;
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());

    private FileQueryExpiration() {
    }

    /**
     * 标记不保存查询正文，只绑定同一冻结操作及完整源/结果，不能用于另一份计划。
     */
    private record Pending(int format, String token, String planDigest, String sourceDigest, String resultDigest) {
    }

    /**
     * 只观察本次锁内状态；不补写正文、同步结果目录或删除恢复标记。
     */
    static ExpirationRecovery.Review review(Path state, Path source, Path planFile, String token, String planDigest)
            throws IOException {
        MetadataMaintenance.validateToken(token);
        Path root = stateRoot(state, source, planFile);
        var prepared = SnapshotExpiration.prepare(source, planFile, planDigest);
        var expected = new Pending(1, token, planDigest, MetadataSnapshots.report(prepared.source()).digest(),
                MetadataSnapshots.report(prepared.result()).digest());
        try (var permit = MetadataMaintenance.exclusive(root)) {
            MetadataMaintenance.requireFrozen(MetadataMaintenance.fileStatus(root), token);
            Path pending = root.resolve(MARKER);
            var journal = !Files.exists(pending, LinkOption.NOFOLLOW_LINKS) ? ExpirationRecovery.Journal.NONE
                    : expected.equals(readPending(pending)) ? ExpirationRecovery.Journal.MATCHED
                      : ExpirationRecovery.Journal.OTHER_OPERATION;
            return ExpirationRecovery.assess("FILE", planDigest, prepared,
                    MetadataSnapshots.readFilesForExpiration(root), journal);
        }
    }

    static MetadataSnapshots.ExpirationResult apply(Path state, Path source, Path planFile, String token,
                                                    String planDigest, Set<String> capabilities) throws IOException {
        MetadataMaintenance.validateToken(token);
        Path root = stateRoot(state, source, planFile);
        var prepared = SnapshotExpiration.prepare(source, planFile, planDigest);
        var expected = MetadataSnapshots.report(prepared.result());
        SnapshotImport.authorize(prepared.result(),
                new MetadataSnapshots.ImportApproval(expected.digest(), capabilities));
        var marker = new Pending(1, token, planDigest,
                MetadataSnapshots.report(prepared.source()).digest(), expected.digest());
        try (var permit = MetadataMaintenance.exclusive(root)) {
            MetadataMaintenance.requireFrozen(MetadataMaintenance.fileStatus(root), token);
            Path pending = root.resolve(MARKER);
            boolean recovering = Files.exists(pending, LinkOption.NOFOLLOW_LINKS);
            SortedMap<String, byte[]> current;
            if (recovering) {
                if (!marker.equals(readPending(pending))) throw new IOException("未完成维护与本次计划或冻结标识不同");
                current = MetadataSnapshots.readFilesForExpiration(root);
                requireRecoverable(prepared, current);
            } else {
                current = MetadataSnapshots.readFiles(root);
                if (!equal(prepared.result(), current)) {
                    MetadataSnapshots.compare(prepared.source(), current);
                    // 标记必须先持久化；之后任何中断都要求同一原计划恢复，不能直接解冻。
                    MappingStore.writeAtomically(pending, JSON.writeValueAsBytes(marker));
                    recovering = true;
                }
            }
            boolean reused = equal(prepared.result(), current);
            for (var entry : prepared.result().entrySet()) {
                if (!Arrays.equals(entry.getValue(), current.get(entry.getKey()))) {
                    MappingStore.writeAtomically(root.resolve(entry.getKey()), entry.getValue());
                }
            }
            MetadataSnapshots.compare(prepared.result(), MetadataSnapshots.readFilesForExpiration(root));
            // 即使上次替换已完成但目录同步失败，也必须先补齐所有变化目录的同步，再移除标记。
            syncResult(root, prepared);
            if (recovering) Files.delete(pending);
            force(root);
            return new MetadataSnapshots.ExpirationResult(planDigest, expected, reused);
        }
    }

    private static Path stateRoot(Path state, Path source, Path planFile) throws IOException {
        Path root = SnapshotImport.fileTarget(source, state);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("到期状态目录必须已经存在");
        if (planFile.toRealPath().startsWith(root)) throw new IOException("到期计划必须保存在状态目录之外");
        return root;
    }

    /**
     * 存在任何形式的标记都先拒绝；损坏或符号链接标记不能通过删除冻结标识绕过。
     */
    static void requireSettled(Path root) {
        if (Files.exists(root.resolve(MARKER), LinkOption.NOFOLLOW_LINKS)) {
            throw new MetadataFailure(MetadataFailure.Reason.STORE_FROZEN,
                    "存在未完成的查询到期维护，请保持冻结并使用原源包和原计划恢复");
        }
    }

    private static Pending readPending(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_MARKER_BYTES) {
            throw new IOException("查询到期恢复标记损坏或不是普通文件");
        }
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_MARKER_BYTES + 1);
            if (bytes.length > MAX_MARKER_BYTES) throw new IOException("查询到期恢复标记超过上限");
            return JSON.readValue(bytes, Pending.class);
        }
    }

    /**
     * 只在已验证的恢复标记下允许候选正文处于原值或核准结果，其余所有文档仍须完全相同。
     */
    private static void requireRecoverable(SnapshotExpiration.Prepared prepared, SortedMap<String, byte[]> current)
            throws IOException {
        if (!prepared.source().keySet().equals(current.keySet())) throw new IOException("恢复时文档集合已变化");
        for (var entry : current.entrySet()) {
            String key = entry.getKey();
            if (!Arrays.equals(entry.getValue(), prepared.source().get(key))
                    && !Arrays.equals(entry.getValue(), prepared.result().get(key))) {
                throw new IOException("恢复时文档不属于原状态或核准结果：" + key);
            }
        }
    }

    private static boolean equal(SortedMap<String, byte[]> expected, SortedMap<String, byte[]> actual) {
        return expected.keySet().equals(actual.keySet()) && expected.entrySet().stream()
                .allMatch(entry -> Arrays.equals(entry.getValue(), actual.get(entry.getKey())));
    }

    private static void syncResult(Path root, SnapshotExpiration.Prepared prepared) throws IOException {
        var directories = new HashSet<Path>();
        for (var entry : prepared.result().entrySet()) {
            if (!Arrays.equals(entry.getValue(), prepared.source().get(entry.getKey()))) {
                directories.add(root.resolve(entry.getKey()).getParent());
            }
        }
        for (var directory : directories) force(directory);
        force(root);
    }

    private static void force(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
