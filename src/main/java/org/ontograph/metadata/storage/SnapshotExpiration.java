package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.SortedMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.Schema;
import org.ontograph.workbench.QueryHistoryMaintenance;

/**
 * 离线到期计划的文件边界；所有输出与源包分离，结果丢失时只核对已有字节。
 */
final class SnapshotExpiration {
    private static final int MAX_PLAN_BYTES = 8 * 1024 * 1024;
    private static final ObjectMapper JSON = Schema.strictMapper(new ObjectMapper());

    private SnapshotExpiration() {
    }

    /**
     * 同一批已校验字节供离线构建和冻结库应用共用，防止两条路径使用不同转换规则。
     */
    record Prepared(SortedMap<String, byte[]> source, SortedMap<String, byte[]> result) {
    }

    static QueryHistoryMaintenance.Plan plan(Path source, Path target, int keepLatest,
                                             String retentionId, String expiredAt) throws IOException {
        Path absolute = separate(source, target);
        var values = MetadataSnapshots.readBundle(source);
        MetadataSnapshots.validate(values);
        var plan = QueryHistoryMaintenance.plan(values, MetadataSnapshots.manifest(values).digest(),
                keepLatest, retentionId, expiredAt);
        byte[] encoded = JSON.writeValueAsBytes(plan);
        if (encoded.length > MAX_PLAN_BYTES) throw new IOException("到期计划超过8 MiB");
        try (var output = MetadataMaintenance.exclusive(absolute.getParent())) {
            if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(encoded, readPlanBytes(absolute)))
                    throw new IOException("已有计划内容不同，不能覆盖");
                forceParent(absolute); // 补齐上次可能在发布后失败的目录同步。
                return plan;
            }
            Path temporary = Files.createTempFile(absolute.getParent(), ".query-expiration-", ".plan");
            try {
                try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    var buffer = ByteBuffer.wrap(encoded);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
                // 同目录硬链接以CREATE_NEW语义发布完整文件，避免原子移动替换并发出现的已有计划。
                Files.createLink(absolute, temporary);
                forceParent(absolute);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        return plan;
    }

    static MetadataSnapshots.ExpirationResult build(Path source, Path planFile, Path target, String digest)
            throws IOException {
        Path absolute = separate(source, target);
        if (absolute.equals(planFile.toRealPath())) throw new IOException("结果目录不能覆盖计划文件");
        var prepared = prepare(source, planFile, digest);
        var transformed = prepared.result();
        try (var output = MetadataMaintenance.exclusive(absolute.getParent())) {
            boolean reused = Files.exists(absolute, LinkOption.NOFOLLOW_LINKS);
            if (reused) {
                var actual = MetadataSnapshots.readBundle(absolute);
                MetadataSnapshots.validate(actual);
                MetadataSnapshots.compare(transformed, actual);
                forceParent(absolute);
            } else {
                MetadataSnapshots.writeBundle(absolute, transformed);
            }
            return new MetadataSnapshots.ExpirationResult(digest, MetadataSnapshots.report(transformed), reused);
        }
    }

    static Prepared prepare(Path source, Path planFile, String digest) throws IOException {
        QueryHistoryMaintenance.Plan plan;
        try {
            plan = JSON.readValue(readPlanBytes(planFile), QueryHistoryMaintenance.Plan.class);
        } catch (RuntimeException error) {
            throw new IOException("到期计划JSON或字段不合法", error);
        }
        var values = MetadataSnapshots.readBundle(source);
        MetadataSnapshots.validate(values);
        var transformed = QueryHistoryMaintenance.transform(
                values, MetadataSnapshots.manifest(values).digest(), plan, digest);
        MetadataSnapshots.validate(transformed);
        return new Prepared(values, transformed);
    }

    private static Path separate(Path source, Path target) throws IOException {
        Path origin = source.toRealPath();
        Path requested = target.toAbsolutePath().normalize();
        if (requested.getParent() == null) throw new IOException("到期输出不能使用文件系统根目录");
        Path absolute = requested.getParent().toRealPath().resolve(requested.getFileName());
        if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(absolute)) {
            absolute = absolute.toRealPath();
        }
        if (absolute.startsWith(origin) || origin.startsWith(absolute)) {
            throw new IOException("到期计划/结果必须使用源包之外的独立路径");
        }
        if (Files.isSymbolicLink(absolute)) throw new IOException("到期计划/结果不接受符号链接");
        return absolute;
    }

    private static byte[] readPlanBytes(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_PLAN_BYTES) {
            throw new IOException("到期计划文件缺失、不合法或超过8 MiB");
        }
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_PLAN_BYTES + 1);
            if (bytes.length > MAX_PLAN_BYTES) throw new IOException("到期计划超过8 MiB");
            return bytes;
        }
    }

    private static void forceParent(Path path) throws IOException {
        try (var parent = FileChannel.open(path.getParent(), StandardOpenOption.READ)) {
            parent.force(true);
        }
    }
}
