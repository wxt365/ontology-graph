package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;

import static java.nio.file.StandardOpenOption.*;

/**
 * 文件模式的持久写入闸门。冻结返回前，之前取得许可的写操作必须已经释放。
 */
public final class MetadataMaintenance {
    private MetadataMaintenance() {
    }

    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final String MARKER = ".metadata-frozen";

    public record Status(boolean frozen, String token) {
    }

    public static final class Permit implements AutoCloseable {
        private final ReentrantLock process;
        private final FileChannel channel;
        private final FileLock lock;

        private Permit(ReentrantLock process, FileChannel channel, FileLock lock) {
            this.process = process;
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() throws IOException {
            try {
                if (lock != null) lock.close();
            } finally {
                try {
                    if (channel != null) channel.close();
                } finally {
                    process.unlock();
                }
            }
        }
    }

    static Permit writer(Path root) throws IOException {
        var permit = exclusive(root);
        try {
            FileReaderFloor.verify(root);
            FileQueryExpiration.requireSettled(root);
            if (statusLocked(root).frozen()) throw frozen();
            return permit;
        } catch (IOException | RuntimeException | Error error) {
            permit.close();
            throw error;
        }
    }

    /**
     * 同一线程中的工作台发布可以再进入映射存储，不重复申请操作系统文件锁。
     */
    public static Permit exclusive(Path root) throws IOException {
        Path real = root.toRealPath();
        var process = LOCKS.computeIfAbsent(real, key -> new ReentrantLock());
        if (!process.tryLock())
            throw new MetadataFailure(MetadataFailure.Reason.STORE_BUSY, "元数据写入或维护正在进行");
        if (process.getHoldCount() > 1) return new Permit(process, null, null);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(real.resolve(".metadata-maintenance.lock"), CREATE, WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException error) {
                throw new MetadataFailure(MetadataFailure.Reason.STORE_BUSY, "元数据维护锁被占用");
            }
            if (lock == null) throw new MetadataFailure(MetadataFailure.Reason.STORE_BUSY, "元数据维护锁被占用");
            return new Permit(process, channel, lock);
        } catch (IOException | RuntimeException | Error error) {
            try {
                if (channel != null) channel.close();
            } finally {
                process.unlock();
            }
            throw error;
        }
    }

    public static Status fileStatus(Path root) throws IOException {
        try (var permit = exclusive(root)) {
            return statusLocked(root);
        }
    }

    public static Status freezeFile(Path root, String token) throws IOException {
        validateToken(token);
        try (var permit = exclusive(root)) {
            var status = statusLocked(root);
            if (status.frozen() && !token.equals(status.token()))
                throw new IllegalStateException("状态目录已由其他维护标识冻结");
            if (!status.frozen()) {
                FileQueryExpiration.requireSettled(root);
                MappingStore.writeAtomically(root.resolve(MARKER), token.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
            return new Status(true, token);
        }
    }

    public static Status thawFile(Path root, String token) throws IOException {
        validateToken(token);
        try (var permit = exclusive(root)) {
            requireFrozen(statusLocked(root), token);
            FileReaderFloor.verify(root);
            FileQueryExpiration.requireSettled(root);
            Files.delete(root.resolve(MARKER));
            try (var channel = FileChannel.open(root, READ)) {
                channel.force(true);
            }
            return new Status(false, null);
        }
    }

    private static Status statusLocked(Path root) throws IOException {
        Path file = root.resolve(MARKER);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new Status(false, null);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != 36)
            throw new IOException("冻结标识损坏，拒绝写入");
        String token = Files.readString(file, java.nio.charset.StandardCharsets.US_ASCII);
        validateToken(token);
        return new Status(true, token);
    }

    public static void validateToken(String token) {
        org.ontograph.metadata.SchemaPublication.validateId(token);
    }

    public static void requireFrozen(Status status, String token) {
        validateToken(token);
        if (!status.frozen() || !token.equals(status.token()))
            throw new IllegalStateException("源或目标未由指定维护标识冻结");
    }

    static MetadataFailure frozen() {
        return new MetadataFailure(MetadataFailure.Reason.STORE_FROZEN, "元数据写入已冻结；读取与已有查询仍可使用，请等待维护切换完成");
    }
}
