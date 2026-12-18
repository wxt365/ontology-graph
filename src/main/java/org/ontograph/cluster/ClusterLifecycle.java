package org.ontograph.cluster;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.*;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.bolt.BoltProperties;
import org.ontograph.bolt.BoltServer;
import org.ontograph.metadata.storage.*;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;

/**
 * 启动就绪后登记成员；状态锁不跨外部I/O，排空截止独立于心跳线程。
 */
@Component
public final class ClusterLifecycle {
    public record Status(String instanceId, String node, WorkAdmission.State state, long drainRemainingMs) {
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ClusterLifecycle.class);
    private final ClusterProperties properties;
    private final InstanceIdentity identity;
    private final WorkAdmission admission;
    private final HttpExecutions executions;
    private final GraphService graphs;
    private final BoltServer bolt;
    private final BoltProperties boltProperties;
    private final MetadataDatabase metadata;
    private final ClusterRepository repository;
    private final Object stateLock = new Object();
    // 普通成员写入串行；截止关闭不能等这个锁，避免被正在进行的依赖检查拖住。
    private final ReentrantLock updates = new ReentrantLock();
    private ScheduledExecutorService scheduler, deadlines;
    private ScheduledFuture<?> drainTask;
    private ConfigurableApplicationContext context;
    private boolean starting, registered, closed, stopping, draining;
    private long drainDeadline, generation;

    public ClusterLifecycle(ClusterProperties properties, MetadataStorage storage, InstanceIdentity identity,
                            WorkAdmission admission, HttpExecutions executions, GraphService graphs, BoltServer bolt, BoltProperties boltProperties,
                            HttpAuthProperties authentication, @Value("${graph.http.executions.retention-ms:120000}") long retentionMs,
                            @Value("${graph.http.executions.reservation-timeout-ms:30000}") long reservationMs) throws IOException {
        this.properties = properties;
        this.identity = identity;
        this.admission = admission;
        this.executions = executions;
        this.graphs = graphs;
        this.bolt = bolt;
        this.boltProperties = boltProperties;
        this.metadata = storage.database();
        if (properties.enabled()) {
            if (storage.database() == null)
                throw new IllegalArgumentException("集群模式必须配置共享PostgreSQL或MySQL元数据库");
            if (!authentication.authenticationEnabled() || boltProperties.isEnabled() && boltProperties.getUsername().isBlank())
                throw new IllegalArgumentException("集群必须配置HTTP及已启用Bolt的服务账号");
            if (properties.recoveryMs() < retentionMs + reservationMs + properties.leaseMs())
                throw new IllegalArgumentException("执行归属恢复期须覆盖预留、终态保留及成员租约");
            repository = new ClusterRepository(storage.database());
            repository.verify();
        } else repository = null;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public ClusterRepository repository() {
        if (repository == null) throw new IllegalStateException("集群未启用");
        return repository;
    }

    public Status status() {
        synchronized (stateLock) {
            return snapshot();
        }
    }

    private Status snapshot() {
        return new Status(identity.id(), properties.node(), admission.state(),
                draining ? Math.max(0, (drainDeadline - System.nanoTime()) / 1000000) : 0);
    }

    @EventListener
    public void ready(ApplicationReadyEvent event) throws IOException {
        synchronized (stateLock) {
            if (!enabled() || starting || registered || closed || stopping
                    || !event.getApplicationContext().containsLocalBean("clusterLifecycle")) return;
            starting = true;
            context = event.getApplicationContext();
        }
        updates.lock();
        try {
            long started = System.nanoTime(), wall = System.currentTimeMillis();
            requireHealthy();
            synchronized (stateLock) {
                if (closed || stopping) return;
            }
            repository.register(properties.node(), identity.id(), properties.leaseMs());
            boolean exited;
            synchronized (stateLock) {
                // 登记期间主上下文可能已经关闭；不能在停止后创建线程或恢复准入。
                registered = true;
                exited = closed || stopping;
                if (!exited) {
                    admission.renewAt(WorkAdmission.State.READY, properties.leaseMs(), started, wall);
                    scheduler = executor("ontograph-cluster-heartbeat");
                    deadlines = executor("ontograph-cluster-deadline");
                    scheduler.scheduleWithFixedDelay(this::heartbeat, properties.heartbeatMs(), properties.heartbeatMs(), TimeUnit.MILLISECONDS);
                }
            }
            if (exited) repository.heartbeat(properties.node(), identity.id(), "STOPPED", properties.leaseMs());
        } finally {
            synchronized (stateLock) {
                starting = false;
            }
            updates.unlock();
        }
    }

    private static ScheduledExecutorService executor(String name) {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private void requireHealthy() {
        long started = System.nanoTime();
        try {
            metadata.readerFloor();
        } catch (Exception error) {
            LOG.warn("集群健康校验失败 dependency=METADATA_READER type={} elapsedMs={}",
                    error.getClass().getSimpleName(), (System.nanoTime() - started) / 1000000);
            throw new ClusterFailure(503, "CLUSTER_READER_NOT_READY",
                    "元数据库读取要求不可确认或不受当前程序支持，实例不能接收新工作");
        }
        started = System.nanoTime();
        try {
            graphs.verifyDoris();
        } catch (Exception error) {
            LOG.warn("集群健康校验失败 dependency=DORIS type={} elapsedMs={}",
                    error.getClass().getSimpleName(), (System.nanoTime() - started) / 1000000);
            throw new ClusterFailure(503, "CLUSTER_NOT_READY", "Doris暂不可用，实例不能接收新工作");
        }
        if (boltProperties.isEnabled() && !bolt.isRunning())
            throw new ClusterFailure(503, "CLUSTER_NOT_READY", "Bolt尚未就绪");
    }

    /**
     * 包内可触发同一轮心跳，便于用可控依赖验证截止与迟到续租的竞争。
     */
    void heartbeat() {
        if (!updates.tryLock()) return;
        long token;
        long observedStart = System.nanoTime();
        String stage = "HEALTH";
        try {
            synchronized (stateLock) {
                if (!registered || closed || stopping) return;
                token = generation;
            }
            long started = System.nanoTime(), wall = System.currentTimeMillis();
            boolean healthy = true;
            try {
                requireHealthy();
            } catch (ClusterFailure error) {
                healthy = false;
                // 已有负面证据立即阻止本地新工作，不能等成员表写入或网络恢复之后才关准入。
                synchronized (stateLock) {
                    if (!current(token)) return;
                    admission.unavailable();
                }
            }
            WorkAdmission.State next;
            synchronized (stateLock) {
                if (!current(token)) return;
                next = draining ? WorkAdmission.State.DRAINING
                        : healthy ? WorkAdmission.State.READY : WorkAdmission.State.UNAVAILABLE;
            }
            stage = "MEMBER_RENEW";
            repository.heartbeat(properties.node(), identity.id(), next.name(), properties.leaseMs());
            synchronized (stateLock) {
                if (!current(token)) return;
                admission.renewAt(next, properties.leaseMs(), started, wall);
            }
            long elapsedMs = (System.nanoTime() - started) / 1000000;
            if (elapsedMs >= properties.leaseMs())
                LOG.warn("集群续租响应已超过原租约 elapsedMs={} leaseMs={}", elapsedMs, properties.leaseMs());
            stage = "EXECUTION_REFRESH";
            repository.refresh(identity.id(), executions.trackedLeases().stream()
                    .map(value -> new ClusterRepository.Lease(value.subject(), value.graph(), value.id())).toList(), properties.recoveryMs());
            synchronized (stateLock) {
                if (!current(token)) return;
            }
            stage = "CLEANUP";
            repository.cleanup();
        } catch (Exception error) {
            synchronized (stateLock) {
                if (closed || stopping) return;
                admission.unavailable();
            }
            LOG.warn("集群心跳或执行归属续期失败 stage={} type={} elapsedMs={}；停止接收新工作并保留原执行观察",
                    stage, error.getClass().getSimpleName(), (System.nanoTime() - observedStart) / 1000000);
        } finally {
            updates.unlock();
        }
    }

    private boolean current(long token) {
        return generation == token && !closed && !stopping;
    }

    private void requireRunning() {
        if (!enabled() || !registered || closed || stopping)
            throw new ClusterFailure(409, "CLUSTER_NOT_RUNNING", "当前实例没有活动集群登记");
    }

    private void requireCurrent(long token) {
        requireRunning();
        if (generation != token)
            throw new ClusterFailure(409, "CLUSTER_COMMAND_SUPERSEDED", "实例状态已变化，请读取原实例状态");
        if (draining && System.nanoTime() - drainDeadline >= 0)
            throw new ClusterFailure(409, "CLUSTER_DRAIN_EXPIRED", "排空期限已结束，不能恢复当前代次");
    }

    public Status command(String action) throws IOException {
        if (!"DRAIN".equals(action) && !"RESUME".equals(action))
            throw new IllegalArgumentException("action只能为DRAIN或RESUME");
        long token;
        synchronized (stateLock) {
            requireRunning();
            if ("DRAIN".equals(action) && !draining) {
                draining = true;
                drainDeadline = System.nanoTime() + properties.drainMs() * 1000000;
                long deadlineGeneration = ++generation;
                // 在等待元数据库写入之前设置期限；重复DRAIN不延长这一代截止。
                drainTask = deadlines.schedule(() -> expireDrain(deadlineGeneration), properties.drainMs(), TimeUnit.MILLISECONDS);
            }
            if ("DRAIN".equals(action)) admission.drain();
            token = generation;
        }
        updates.lock();
        try {
            synchronized (stateLock) {
                requireCurrent(token);
            }
            long started = System.nanoTime(), wall = System.currentTimeMillis();
            if ("RESUME".equals(action)) {
                try {
                    requireHealthy();
                } catch (ClusterFailure error) {
                    synchronized (stateLock) {
                        if (current(token)) admission.unavailable();
                    }
                    throw error;
                }
            }
            synchronized (stateLock) {
                requireCurrent(token);
            }
            repository.heartbeat(properties.node(), identity.id(), action.equals("DRAIN") ? "DRAINING" : "READY", properties.leaseMs());
            synchronized (stateLock) {
                requireCurrent(token);
                if ("RESUME".equals(action)) {
                    draining = false;
                    drainDeadline = 0;
                    generation++;
                    if (drainTask != null) drainTask.cancel(false);
                    admission.renewAt(WorkAdmission.State.READY, properties.leaseMs(), started, wall);
                }
                return snapshot();
            }
        } finally {
            updates.unlock();
        }
    }

    private void expireDrain(long token) {
        ConfigurableApplicationContext closing;
        synchronized (stateLock) {
            if (!current(token) || !draining) return;
            stopping = true;
            generation++;
            admission.stop();
            closing = context;
        }
        // 独立关闭线程复用HTTP/JDBC/Bolt回收，不等待心跳I/O或在当前调度线程关闭自身。
        var thread = new Thread(closing::close, "ontograph-cluster-drain-close");
        thread.setDaemon(true);
        thread.start();
    }

    @EventListener(ContextClosedEvent.class)
    @Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 1)
    public void contextClosing(ContextClosedEvent event) {
        if (event.getApplicationContext().containsLocalBean("clusterLifecycle")) close();
    }

    @PreDestroy
    public void close() {
        boolean notify;
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            stopping = true;
            generation++;
            admission.stop();
            if (drainTask != null) drainTask.cancel(false);
            if (scheduler != null) scheduler.shutdownNow();
            if (deadlines != null) deadlines.shutdownNow();
            notify = registered;
        }
        // STOPPED写入由存储端防止迟到心跳复活；不持状态锁或等待普通更新锁。
        if (notify) try {
            repository.heartbeat(properties.node(), identity.id(), "STOPPED", properties.leaseMs());
        } catch (Exception error) {
            LOG.warn("关闭时无法更新集群成员状态，将由租约到期确认不可达");
        }
    }
}
