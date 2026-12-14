package org.ontograph.metadata.storage;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.ontograph.metadata.MetadataFailure;

import static java.nio.file.StandardOpenOption.*;

/**
 * 文件模式沿用进程锁加文件锁；共享库模式由外层数据库事务负责互斥。
 */
public final class MetadataFileLock implements AutoCloseable {
    private final ReentrantLock process;
    private final FileChannel channel;
    private final FileLock lock;
    private final MetadataMaintenance.Permit permit;

    private MetadataFileLock(ReentrantLock process, FileChannel channel, FileLock lock, MetadataMaintenance.Permit permit) {
        this.process = process;
        this.channel = channel;
        this.lock = lock;
        this.permit = permit;
    }

    public static MetadataFileLock acquire(ReentrantLock process, Path path, MetadataDatabase database, Supplier<MetadataFailure> busy) throws IOException {
        if (database != null) {
            if (!database.inTransaction()) throw new IllegalStateException("共享元数据写入缺少事务");
            return new MetadataFileLock(null, null, null, null);
        }
        Path root = path.getFileName().toString().equals(".write.lock") ? path.getParent().getParent() : path.getParent();
        var permit = MetadataMaintenance.writer(root);
        if (!process.tryLock()) {
            permit.close();
            throw busy.get();
        }
        FileChannel channel = null;
        try {
            channel = FileChannel.open(path, CREATE, WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException error) {
                throw busy.get();
            }
            if (lock == null) throw busy.get();
            return new MetadataFileLock(process, channel, lock, permit);
        } catch (IOException | RuntimeException | Error error) {
            try {
                if (channel != null) channel.close();
            } catch (IOException close) {
                error.addSuppressed(close);
            }
            process.unlock();
            try {
                permit.close();
            } catch (IOException close) {
                error.addSuppressed(close);
            }
            throw error;
        }
    }

    /**
     * 共享库通过文档事务合同确认锁，FILE继续沿用维护闸门及原进程/文件锁。
     */
    public static MetadataFileLock acquireDocuments(ReentrantLock process, Path path, MetadataDocuments documents,
                                                    Supplier<MetadataFailure> busy) throws IOException {
        if (documents.shared()) {
            if (!documents.inTransaction()) throw new IllegalStateException("共享元数据写入缺少事务");
            return new MetadataFileLock(null, null, null, null);
        }
        return acquire(process, path, (MetadataDatabase) null, busy);
    }

    @Override
    public void close() throws IOException {
        try {
            if (lock != null) lock.close();
        } finally {
            try {
                if (channel != null) channel.close();
            } finally {
                try {
                    if (process != null) process.unlock();
                } finally {
                    if (permit != null) permit.close();
                }
            }
        }
    }
}
