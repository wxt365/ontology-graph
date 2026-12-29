package org.ontograph.analysis;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import org.ontograph.cluster.ClusterProperties;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.SourceFailure;
import org.ontograph.metadata.SourcePolicy;
import org.ontograph.metadata.SourceGuard;
import org.ontograph.metadata.SourceAccess;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.metadata.storage.MetadataStorage;

/** WCC异步作业门面：幂等提交、独立后台额度、持久终态及完整结果页。 */
@Service
public final class AnalysisJobs implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AnalysisJobs.class);
    /** 分批维护，避免大量保留作业的一次全目录回读长期阻塞状态/取消通道。 */
    private static final int MAINTENANCE_BATCH = 32;
    private String maintenanceAfter;
    private boolean maintenanceSweepFailed;
    private SourceGuard guard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void sourceGuard(SourceGuard guard) {
        this.guard = guard;
    }

    /** 结果由冻结的原始投影授权，不能用当前版本的同名表替代。 */
    private void checkSource(Schema schema) {
        var policy = guard == null ? SourcePolicy.SINGLE : guard.policy();
        policy.check(schema);
        if (!policy.multiDatabaseEnabled()) return;
        try (var connection = source.getConnection()) {
            SourceAccess.verify(connection, schema, policy);
        } catch (SQLException error) {
            throw SourceFailure.unavailable(error);
        }
    }

    private final AnalysisProperties limits;
    private final javax.sql.DataSource source;
    private final MappingStore mappings;
    private final WorkAdmission admission;
    private final AnalysisStore store;
    private final String ownerNode, instance;
    private final List<String> availableNodes;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService maintenance;
    private final Map<String, Task> active = new HashMap<>();
    /** 读取不可变结果时仅固定当前作业，避免大页解码持有整个节点的调度锁。 */
    private final Map<String, Integer> readers = new HashMap<>();
    // 已过期的状态可能长期保留；只在清理成功后跳过后续目录扫描和同步。
    private final Set<String> expiredCleaned = new HashSet<>();
    private volatile boolean closing;
    private volatile boolean storageHealthy = true;

    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisJobs(AnalysisProperties limits, AnalysisConnections connections, ObjectMapper json,
                        @Value("${graph.state-dir}") Path metadataRoot, MetadataStorage metadata,
                        WorkAdmission admission, ClusterProperties cluster, InstanceIdentity identity,
                        MeterRegistry metrics) throws IOException {
        this(limits, connections.source(), json, metadataRoot, metadata.database(), admission, cluster, identity, metrics);
    }

    /** 嵌入式验证显式注入作业DataSource，不启动真实连接池或改变在线服务。 */
    AnalysisJobs(AnalysisProperties limits, javax.sql.DataSource source, ObjectMapper json, Path metadataRoot,
                 org.ontograph.metadata.storage.MetadataDatabase database, WorkAdmission admission,
                 ClusterProperties cluster, InstanceIdentity identity, MeterRegistry metrics) throws IOException {
        this(limits, source, json, metadataRoot, database, admission, cluster, identity, metrics, AnalysisStore::new);
    }

    /** 允许在独占目录中精确验证原子提交失败和慢读；生产入口始终使用真实存储。 */
    @FunctionalInterface
    interface StoreFactory {
        AnalysisStore open(Path root, ObjectMapper json, AnalysisProperties limits) throws IOException;
    }

    AnalysisJobs(AnalysisProperties limits, javax.sql.DataSource source, ObjectMapper json, Path metadataRoot,
                 org.ontograph.metadata.storage.MetadataDatabase database, WorkAdmission admission,
                 ClusterProperties cluster, InstanceIdentity identity, MeterRegistry metrics, StoreFactory stores) throws IOException {
        this.limits = limits;
        this.source = source;
        this.admission = admission;
        this.ownerNode = cluster.enabled() ? cluster.node() : "local";
        this.instance = identity.id();
        availableNodes = cluster.enabled() ? cluster.peers().keySet().stream().sorted().toList() : List.of("local");
        mappings = new MappingStore(metadataRoot, json, database);
        Path state = metadataRoot.toAbsolutePath().normalize();
        Path artifacts = limits.stateDir().isBlank() ? state.resolveSibling(state.getFileName() + "-analysis")
                : Path.of(limits.stateDir()).toAbsolutePath().normalize();
        Path realState = canonical(state), realArtifacts = canonical(artifacts);
        if (realArtifacts.startsWith(realState) || realState.startsWith(realArtifacts))
            throw new IllegalArgumentException("graph.analysis.state-dir须与元数据目录分离，不能嵌套");
        AnalysisStore.validateCapacity(limits);
        store = stores.open(artifacts.resolve(ownerNode), json, limits);
        BlockingQueue<Runnable> queue = limits.maxQueued() == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(limits.maxQueued());
        executor = new ThreadPoolExecutor(limits.workers(), limits.workers(), 0, TimeUnit.MILLISECONDS, queue,
                Thread.ofPlatform().name("ontograph-analysis-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
        maintenance = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("ontograph-analysis-retention").factory());
        metrics.gauge("ontograph.analysis.active", active, value -> activeCount());
        metrics.gauge("ontograph.analysis.queued", executor, value -> value.getQueue().size());
        metrics.gauge("ontograph.analysis.disk.bytes", store, AnalysisStore::diskBytes);
        maintenance.scheduleWithFixedDelay(this::maintainSafely, 1, 1, TimeUnit.SECONDS);
    }

    /** 尚未创建的配置目录也按最近已存在祖先解析，防止路径别名把结果写进元数据快照。 */
    private static Path canonical(Path path) throws IOException {
        var missing = new ArrayDeque<String>();
        Path existing = path;
        while (!java.nio.file.Files.exists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            missing.push(existing.getFileName().toString()); existing = existing.getParent();
        }
        Path resolved = existing.toRealPath();
        while (!missing.isEmpty()) resolved = resolved.resolve(missing.pop());
        return resolved.normalize();
    }

    public String ownerNode() { return ownerNode; }
    public boolean healthy() { return !closing && storageHealthy; }
    private synchronized int activeCount() { return active.size(); }

    /** 相同ID和相同完整输入返回原记录；已接受作业不受后续映射版本变化影响。 */
    public AnalysisJob.Status submit(String graph, String owner, String id, String subject,
                                                   WccProjection projection) throws IOException {
        validate(graph, owner, id, subject);
        if (projection == null) throw new IllegalArgumentException("必须提供WCC投影");
        // 读取冻结输入后释放调度锁，避免慢速来源检查阻塞取消和进度更新。
        Schema schema;
        synchronized (this) {
            var previous = replay(graph, id, subject, projection);
            schema = previous == null ? bindings(graph, projection) : previous.schema();
        }
        if (guard != null) guard.write(schema);
        checkSource(schema);
        synchronized (this) {
            var previous = replay(graph, id, subject, projection);
            if (previous != null) return AnalysisJob.status(expire(previous));
            if (!bindings(graph, projection).equals(schema))
                throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "WCC投影输入已改变");
            return enqueue(graph, id, subject, projection, schema);
        }
    }

    private AnalysisJob.Record replay(String graph, String id, String subject, WccProjection projection)
            throws IOException {
        if (store.deleted(id, graph, subject)) throw new AnalysisFailure(410, "ANALYSIS_DELETED", "作业已显式删除，不能重放旧标识");
        var previous = store.find(id);
        if (previous != null) {
            requireScope(previous, graph, subject);
            if (!previous.projection().equals(projection))
                throw new AnalysisFailure(409, "ANALYSIS_CONFLICT", "作业标识已绑定不同投影，不能重放或改参");
        }
        return previous;
    }

    private Schema bindings(String graph, WccProjection projection) throws IOException {
        var published = mappings.current(graph);
        if (published == null) throw new MetadataFailure(MetadataFailure.Reason.GRAPH_NOT_FOUND, "图尚未发布");
        if (published.version() != projection.mappingVersion())
            throw new MetadataFailure(MetadataFailure.Reason.VERSION_CONFLICT, "WCC投影版本与当前映射版本不一致");
        return projection.bindings(published.schema());
    }

    private AnalysisJob.Status enqueue(String graph, String id, String subject, WccProjection projection,
                                       Schema schema) throws IOException {
        if (closing || !storageHealthy || !admission.accepting())
            throw new AnalysisFailure(503, "ANALYSIS_NOT_ACCEPTING", "实例当前不接受新图分析作业");
        if (active.size() >= limits.workers() + limits.maxQueued())
            throw new AnalysisFailure(503, "ANALYSIS_BUSY", "后台运行及排队额度已满，不自动重试作业");
        AnalysisFailure.limit("JOBS", limits.maxJobs(), store.size() + 1L);
        String now = Instant.now().toString();
        var record = new AnalysisJob.Record(AnalysisJob.FORMAT, id, graph, ownerNode, instance, subject, projection,
                schema, now, now, null, AnalysisJob.State.QUEUED, AnalysisJob.Progress.EMPTY, null, null);
        try {
            store.save(record);
        } catch (IOException error) {
            // 原子移动后的目录同步也可能失败，保留原标识，交由维护线程检查磁盘状态。
            storageFailed();
            throw error;
        }
        var task = new Task(id);
        active.put(id, task);
        try { executor.execute(task); }
        catch (RejectedExecutionException error) {
            active.remove(id);
            store.save(change(record, AnalysisJob.State.FAILED, record.progress(),
                    new AnalysisJob.Failure("ANALYSIS_BUSY", null, null, null), null));
        }
        return AnalysisJob.status(store.find(id));
    }

    public AnalysisJob.Status status(String graph, String owner, String id, String subject) throws IOException {
        AnalysisJob.Record job;
        synchronized (this) {
            job = expire(required(graph, owner, id, subject));
        }
        checkSource(job.schema());
        return AnalysisJob.status(job);
    }

    public AnalysisJob.Listing list(String graph, String owner, String subject, String after, int limit) throws IOException {
        MappingStore.validateGraph(graph);
        if (!ownerNode.equals(owner)) throw new AnalysisFailure(409, "ANALYSIS_OWNER", "请选择作业所属节点");
        if (after != null) SchemaPublication.validateId(after);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("作业列表limit须为1..100");
        var result = new ArrayList<AnalysisJob.Status>();
        String last = null;
        int scanned = 0;
        // 页游标按扫描槽位前进，跨图/主体条目也消耗扫描额度，不无界读完整正文。
        int scanLimit = Math.min(400, Math.max(20, limit * 4));
        var checked = new java.util.HashSet<Schema>();
        for (String id : store.idsAfter(after, scanLimit + 1)) {
            if (result.size() == limit || scanned == scanLimit)
                return new AnalysisJob.Listing(ownerNode, instance, availableNodes, result, last);
            scanned++; last = id;
            if (closing) throw new AnalysisFailure(503, "ANALYSIS_NOT_ACCEPTING", "作业服务正在关闭");
            var record = store.find(id);
            if (record == null || !record.graph().equals(graph) || !record.subject().equals(subject)) continue;
            if (due(record)) {
                // 只在过期转换时竞争调度锁。锁外读到的记录可能已删除，不能用旧快照回写。
                synchronized (this) {
                    if (closing) throw new AnalysisFailure(503, "ANALYSIS_NOT_ACCEPTING", "作业服务正在关闭");
                    record = store.find(id);
                    if (record == null) continue;
                    requireScope(record, graph, subject);
                    record = expire(record);
                }
            }
            if (checked.add(record.schema())) checkSource(record.schema());
            result.add(AnalysisJob.status(record));
        }
        return new AnalysisJob.Listing(ownerNode, instance, availableNodes, result, null);
    }

    public synchronized AnalysisJob.Status cancel(String graph, String owner, String id, String subject) throws IOException {
        var record = required(graph, owner, id, subject);
        if (record.state().terminal()) return AnalysisJob.status(expire(record));
        var task = active.get(id);
        if (task == null) throw new AnalysisFailure(409, "ANALYSIS_STATE_UNKNOWN", "作业尚未恢复为可确认状态");
        record = change(record, AnalysisJob.State.CANCEL_REQUESTED, record.progress(), null, null);
        store.save(record);
        task.cancellation.cancel();
        if (executor.remove(task)) {
            // 任务已成功离队，工作线程不会再执行 finally。终态写失败时交给维护线程恢复。
            try {
                store.discardResults(id);
                record = change(record, AnalysisJob.State.CANCELLED, record.progress(), null, null);
                store.save(record);
            } catch (IOException | RuntimeException error) {
                storageFailed();
                throw error;
            } finally {
                active.remove(id);
            }
        }
        return AnalysisJob.status(record);
    }

    public AnalysisJob.Page page(String graph, String owner, String id, String subject,
                                 String after, int limit) throws IOException {
        AnalysisJob.Record job;
        synchronized (this) {
            if (closing) throw new AnalysisFailure(503, "ANALYSIS_NOT_ACCEPTING", "作业服务正在关闭");
            job = expire(required(graph, owner, id, subject));
            if (job.state() != AnalysisJob.State.SUCCEEDED) return store.page(job, after, limit);
            readers.merge(id, 1, Integer::sum);
        }
        try {
            checkSource(job.schema());
            return store.page(job, after, limit);
        } finally {
            synchronized (this) {
                readers.compute(id, (key, count) -> count == 1 ? null : count - 1);
                if (closing && readers.isEmpty()) notifyAll();
            }
        }
    }

    public synchronized void delete(String graph, String owner, String id, String subject) throws IOException {
        var value = required(graph, owner, id, subject);
        if (!value.state().terminal() || active.containsKey(id))
            throw new AnalysisFailure(409, "ANALYSIS_ACTIVE", "活动作业须先取消并确认终态，不能直接删除");
        if (readers.containsKey(id))
            throw new AnalysisFailure(409, "ANALYSIS_READING", "结果页正在读取，请稍后再删除");
        store.delete(id);
        expiredCleaned.remove(id);
    }

    private void validate(String graph, String owner, String id, String subject) {
        MappingStore.validateGraph(graph); SchemaPublication.validateId(id);
        if (!ownerNode.equals(owner)) throw new AnalysisFailure(409, "ANALYSIS_OWNER", "作业属于其他节点，请使用所属节点");
        if (subject == null || subject.isBlank() || subject.length() > 1024) throw new IllegalArgumentException("作业主体不合法");
    }

    private AnalysisJob.Record required(String graph, String owner, String id, String subject) throws IOException {
        validate(graph, owner, id, subject);
        var value = store.find(id);
        if (value == null) throw new AnalysisFailure(404, "ANALYSIS_NOT_FOUND", "作业不存在或已删除，请勿自动重放");
        requireScope(value, graph, subject); return value;
    }

    private void requireScope(AnalysisJob.Record value, String graph, String subject) {
        if (!value.graph().equals(graph) || !value.subject().equals(subject) || !value.ownerNode().equals(ownerNode))
            throw new AnalysisFailure(404, "ANALYSIS_NOT_FOUND", "作业不存在或不属于当前主体和图");
    }

    private static boolean due(AnalysisJob.Record record) {
        return record.state().terminal() && record.state() != AnalysisJob.State.EXPIRED && record.expiresAt() != null
                && !Instant.now().isBefore(Instant.parse(record.expiresAt()));
    }

    private AnalysisJob.Record expire(AnalysisJob.Record record) throws IOException {
        if (due(record)) {
            // 先撤销成功可读标记，再清理结果；任意中断均可在下轮继续，不出现成功空结果。
            record = change(record, AnalysisJob.State.EXPIRED, record.progress(), record.failure(), null);
            store.save(record);
        }
        if (record.state() == AnalysisJob.State.EXPIRED && !readers.containsKey(record.id())
                && !expiredCleaned.contains(record.id())) {
            store.discardResults(record.id());
            expiredCleaned.add(record.id());
        }
        return record;
    }

    private void maintainSafely() {
        try {
            var ids = store.idsAfter(maintenanceAfter, MAINTENANCE_BATCH + 1);
            int end = Math.min(ids.size(), MAINTENANCE_BATCH);
            for (int index = 0; index < end; index++) {
                // 每条作业单独进行状态转换，取消和提交无需等整批维护结束。
                synchronized (this) {
                    if (closing) return;
                    maintenanceAfter = ids.get(index);
                    try {
                        maintain(maintenanceAfter);
                    } catch (IOException | RuntimeException error) {
                        storageFailed();
                        LOG.warn("图分析作业维护失败 jobId={} type={}", maintenanceAfter, error.getClass().getSimpleName());
                    }
                }
            }
            if (end == ids.size()) {
                synchronized (this) {
                    storageHealthy = !maintenanceSweepFailed;
                    maintenanceAfter = null;
                    maintenanceSweepFailed = false;
                }
            }
        } catch (RuntimeException error) {
            storageFailed();
            LOG.warn("图分析保留维护失败，暂停新作业 type={}", error.getClass().getSimpleName());
        }
    }

    private synchronized void storageFailed() {
        storageHealthy = false;
        maintenanceSweepFailed = true;
    }

    private void maintain(String id) throws IOException {
        if (active.containsKey(id)) return;
        var record = store.find(id);
        if (record == null) return;
        if (record.state().terminal()) {
            expire(record);
        } else {
            store.discardResults(id);
            store.save(change(record, AnalysisJob.State.INTERRUPTED, record.progress(),
                    new AnalysisJob.Failure("STATE_PERSISTENCE_INTERRUPTED", null, null, null), null));
        }
    }

    private AnalysisJob.Record change(AnalysisJob.Record value, AnalysisJob.State state, AnalysisJob.Progress progress,
                                      AnalysisJob.Failure failure, AnalysisJob.ResultInfo result) {
        String now = Instant.now().toString();
        String expires = state.terminal() ? value.expiresAt() == null
                ? Instant.now().plusMillis(limits.retentionMs()).toString() : value.expiresAt() : null;
        return new AnalysisJob.Record(value.format(), value.id(), value.graph(), value.ownerNode(), value.ownerInstance(),
                value.subject(), value.projection(), value.schema(), value.submittedAt(), now, expires,
                state, progress, failure, result);
    }

    private final class Task implements Runnable {
        private final String id;
        private final QueryCancellation cancellation = new QueryCancellation();
        private AnalysisRun run;
        Task(String id) { this.id = id; }

        private void progress(AnalysisJob.Progress progress) {
            synchronized (AnalysisJobs.this) {
                try {
                    var value = store.find(id);
                    store.save(change(value, value.state(), progress, value.failure(), null));
                } catch (IOException error) { throw new UncheckedIOException(error); }
            }
        }

        private AnalysisJob.Record state(AnalysisJob.State state) throws IOException, SQLException {
            synchronized (AnalysisJobs.this) {
                cancellation.check();
                var value = store.find(id);
                value = change(value, state, run == null ? value.progress() : run.snapshot(), null, null);
                store.save(value); return value;
            }
        }

        @Override public void run() {
            run = new AnalysisRun(limits, cancellation, this::progress);
            try {
                var value = state(AnalysisJob.State.LOADING);
                checkSource(value.schema());
                WccLoader.Projection loaded;
                long started = System.nanoTime();
                var db = source.getConnection();
                try (var owned = cancellation.closing(db)) {
                    run.check(); loaded = WccLoader.load(value.graph(), value.projection(), value.schema(), db, run);
                }
                run.stage("load", System.nanoTime() - started);
                state(AnalysisJob.State.COMPUTING); started = System.nanoTime();
                var result = loaded.engine().compute(loaded.mappingDigest());
                run.stage("compute", System.nanoTime() - started);
                state(AnalysisJob.State.WRITING); started = System.nanoTime();
                checkSource(value.schema());
                var pages = store.results(id, result, loaded.mappingDigest(), run);
                run.stage("write", System.nanoTime() - started);
                synchronized (AnalysisJobs.this) {
                    run.check();
                    var record = store.find(id);
                    store.save(change(record, AnalysisJob.State.SUCCEEDED, run.snapshot(), null, pages));
                }
            } catch (Exception error) {
                if (error instanceof SQLException sql && !cancellation.isCancelled()) {
                    String state = sql.getSQLState();
                    if (state == null || !state.matches("[A-Za-z0-9]{5}")) state = "unknown";
                    LOG.warn("WCC源端失败 jobId={} sqlState={} vendorCode={} type={}", id, state, sql.getErrorCode(), sql.getClass().getSimpleName());
                }
                synchronized (AnalysisJobs.this) {
                    try {
                        var record = store.find(id);
                        if (record != null && record.state() != AnalysisJob.State.SUCCEEDED) {
                            store.discardResults(id);
                            boolean cancelled = cancellation.isCancelled();
                            boolean unconfirmed = cancelled && cancellation.cancellationFailed();
                            AnalysisJob.Failure detail = cancelled && !unconfirmed ? null : failure(error, unconfirmed);
                            store.save(change(record, cancelled && !unconfirmed ? AnalysisJob.State.CANCELLED : AnalysisJob.State.FAILED,
                                    run.snapshot(), detail, null));
                        }
                    } catch (IOException | RuntimeException persistence) {
                        storageFailed();
                        LOG.warn("图分析终态落盘失败 jobId={} type={}", id, persistence.getClass().getSimpleName());
                    }
                }
            } finally {
                synchronized (AnalysisJobs.this) { active.remove(id); }
            }
        }
    }

    private AnalysisJob.Failure failure(Exception error, boolean cancelUnconfirmed) {
        if (cancelUnconfirmed) return new AnalysisJob.Failure("CANCEL_UNCONFIRMED", null, null, null);
        if (error instanceof AnalysisFailure failure) return failure.detail();
        if (error instanceof Query.ExecutionTimeout || error instanceof java.sql.SQLTimeoutException)
            return new AnalysisJob.Failure("ANALYSIS_TIMEOUT", "TIMEOUT_MS", (long) limits.timeoutMs(), null);
        if (error instanceof Query.ResultLimit limit && limit.limit() != null)
            return new AnalysisJob.Failure("ANALYSIS_LIMIT", limit.limit().constraint(), limit.limit().maximum(), limit.limit().observed());
        return new AnalysisJob.Failure(error instanceof SQLException ? "DORIS_ERROR" : "ANALYSIS_STORAGE_OR_INTERNAL", null, null, null);
    }

    @Override @PreDestroy public void close() throws IOException {
        synchronized (this) {
            if (closing) return;
            closing = true;
            for (var task : active.values()) task.cancellation.cancel();
        }
        maintenance.shutdownNow();
        executor.shutdown();
        boolean finished;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.shutdownMs());
        try {
            finished = executor.awaitTermination(limits.shutdownMs(), TimeUnit.MILLISECONDS);
            synchronized (this) {
                while (finished && !readers.isEmpty()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) { finished = false; break; }
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
            }
        }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); finished = false; }
        if (!finished) {
            executor.shutdownNow();
            // 不能在仍有后台写入时释放目录锁，进程退出后的恢复将把非终态标记为INTERRUPTED。
            LOG.warn("图分析关闭未在期限内结束，持久目录锁保留至进程退出");
            return;
        }
        store.close();
    }
}
