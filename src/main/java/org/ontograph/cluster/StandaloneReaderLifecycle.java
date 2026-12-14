package org.ontograph.cluster;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import jakarta.annotation.PreDestroy;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.FileReaderFloor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 非集群实例定期确认读取要求；请求线程只读取本地准入状态，不同步访问存储。
 */
@Component
@EnableConfigurationProperties(ReaderAdmissionProperties.class)
public final class StandaloneReaderLifecycle {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(StandaloneReaderLifecycle.class);
    private final MetadataDatabase metadata;
    private final Path fileRoot;
    private final boolean enabled;
    private final ReaderAdmissionProperties properties;
    private final WorkAdmission admission;
    private final Object stateLock = new Object();
    private final ReentrantLock checking = new ReentrantLock();
    private ScheduledExecutorService scheduler;
    private boolean started, closed, failed;

    public StandaloneReaderLifecycle(ClusterProperties cluster, MetadataStorage storage,
                                     ReaderAdmissionProperties properties, WorkAdmission admission,
                                     @Value("${graph.state-dir:.ontograph/schemas}") Path root) {
        metadata = storage.database();
        fileRoot = metadata == null ? Objects.requireNonNull(root, "FILE读取准入必须配置状态目录").toAbsolutePath().normalize() : null;
        enabled = !cluster.enabled();
        this.properties = properties;
        this.admission = admission;
    }

    public boolean enabled() {
        return enabled;
    }

    @EventListener
    public void ready(ApplicationReadyEvent event) {
        synchronized (stateLock) {
            if (!enabled || started || closed
                    || !event.getApplicationContext().containsLocalBean("standaloneReaderLifecycle")) return;
            started = true;
        }
        check();
        synchronized (stateLock) {
            if (closed) return;
            scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
                var thread = new Thread(task, "ontograph-reader-admission");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleWithFixedDelay(this::check, properties.intervalMs(), properties.intervalMs(), TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 同一实例最多一轮检查；关闭不等待外部I/O，迟到的结果不能恢复准入。
     */
    void check() {
        if (!checking.tryLock()) return;
        try {
            synchronized (stateLock) {
                if (!enabled || !started || closed) return;
            }
            long nanos = System.nanoTime(), millis = System.currentTimeMillis();
            try {
                if (metadata != null) metadata.readerFloor();
                else FileReaderFloor.verify(fileRoot);
            } catch (Exception error) {
                synchronized (stateLock) {
                    if (closed) return;
                    if (!failed) LOG.warn("元数据读取要求无法确认，停止接收新工作并保留原执行观察");
                    failed = true;
                    admission.unavailable();
                }
                return;
            }
            synchronized (stateLock) {
                if (!closed) {
                    failed = false;
                    admission.readerVerifiedAt(properties.leaseMs(), nanos, millis);
                }
            }
        } finally {
            checking.unlock();
        }
    }

    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    public void contextClosing(ContextClosedEvent event) {
        if (event.getApplicationContext().containsLocalBean("standaloneReaderLifecycle")) close();
    }

    @PreDestroy
    public void close() {
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            if (enabled) admission.stop();
            if (scheduler != null) scheduler.shutdownNow();
        }
    }
}
