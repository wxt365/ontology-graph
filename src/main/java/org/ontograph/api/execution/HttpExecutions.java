package org.ontograph.api.execution;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.function.LongSupplier;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import org.ontograph.executor.QueryFailure;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.cluster.InstanceIdentity;
import org.ontograph.cluster.WorkAdmission;
import org.ontograph.exploration.ElementLookup;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.observability.QuerySummary;
import org.ontograph.workbench.QueryAssets;

/**
 * HTTP查询的有界状态账本；先预留再执行，取消不会被迟到的执行请求越过。
 */
@Service
public final class HttpExecutions {
    public static final String HEADER = "X-Ontograph-Execution-Id";
    public static final String INSTANCE_HEADER = "X-Ontograph-Execution-Instance";

    public enum State {RESERVED, RUNNING, CANCEL_REQUESTED, SUCCEEDED, FAILED, CANCELLED, CANCEL_UNCONFIRMED, EXPIRED}

    public record Status(String instanceId, String id, String graph, String path, State state, String createdAt,
                         String startedAt, String finishedAt, String errorCode) {
    }

    public record Summary(Status execution, QuerySummary query) {
    }

    public record RoutingLease(String subject, String graph, String id) {
    }

    public static final class Failure extends RuntimeException {
        private final int status;
        private final String code;

        Failure(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T execute(QueryCancellation cancellation) throws IOException, SQLException;
    }

    private record Key(String graph, String id, String owner) {
    }

    private static final class Entry {
        final String id, graph, path, owner, createdAt = Instant.now().toString();
        final long created;
        final QueryCancellation cancellation = new QueryCancellation();
        State state = State.RESERVED;
        String startedAt, finishedAt, errorCode;
        long terminalAt;
        boolean confirmed = true;

        Entry(String id, String graph, String path, String owner, long created) {
            this.id = id;
            this.graph = graph;
            this.path = path;
            this.owner = owner;
            this.created = created;
        }
    }

    private final String instance;
    private final WorkAdmission admission;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private final int maximum;
    private final long reservationNanos, retentionNanos;
    private final LongSupplier clock;
    private boolean closing;

    public void requireInstance(String expected) {
        if (expected != null && !instance.equals(expected))
            throw new Failure(409, "EXECUTION_INSTANCE_CHANGED", "服务实例已变化，原执行结果未知，不能作用于新实例执行");
    }

    public HttpExecutions(@Value("${graph.http.executions.max-tracked:1024}") int maximum,
                          @Value("${graph.http.executions.reservation-timeout-ms:30000}") long reservationMs,
                          @Value("${graph.http.executions.retention-ms:120000}") long retentionMs) {
        this(maximum, reservationMs, retentionMs, System::nanoTime);
    }

    @Autowired
    public HttpExecutions(@Value("${graph.http.executions.max-tracked:1024}") int maximum,
                          @Value("${graph.http.executions.reservation-timeout-ms:30000}") long reservationMs,
                          @Value("${graph.http.executions.retention-ms:120000}") long retentionMs, InstanceIdentity identity, WorkAdmission admission) {
        this(maximum, reservationMs, retentionMs, System::nanoTime, identity.id(), admission);
    }

    HttpExecutions(int maximum, long reservationMs, long retentionMs, LongSupplier clock) {
        this(maximum, reservationMs, retentionMs, clock, UUID.randomUUID().toString(), null);
    }

    private HttpExecutions(int maximum, long reservationMs, long retentionMs, LongSupplier clock, String instance, WorkAdmission admission) {
        if (maximum < 1 || maximum > 65536 || reservationMs < 100 || reservationMs > 300000 || retentionMs < 1000 || retentionMs > 3600000)
            throw new IllegalArgumentException("HTTP执行账本配置超出范围");
        this.instance = instance;
        this.admission = admission;
        this.maximum = maximum;
        this.reservationNanos = reservationMs * 1000000;
        this.retentionNanos = retentionMs * 1000000;
        this.clock = clock;
    }

    public String instanceId() {
        return instance;
    }

    public synchronized boolean hasLocal(String graph, String id, String owner) {
        cleanup();
        var entry = entries.get(new Key(graph, id, owner));
        return entry != null && entry.graph.equals(graph) && entry.owner.equals(owner);
    }

    public synchronized List<RoutingLease> trackedLeases() {
        cleanup();
        return entries.values().stream().map(entry -> new RoutingLease(entry.owner, entry.graph, entry.id)).toList();
    }

    public synchronized Status reserve(String graph, String id, String owner, String path) {
        return reserveRegistered(graph, id, owner, path, false);
    }

    /**
     * registered仅由认证后的路由层确认，客户端正文不能设置该值。
     */
    public synchronized Status reserveRegistered(String graph, String id, String owner, String path, boolean registered) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        Objects.requireNonNull(owner, "执行主体不能为空");
        validatePath(graph, path);
        cleanup();
        if (closing) throw new Failure(503, "EXECUTION_SERVICE_STOPPING", "服务正在关闭");
        var previous = entries.get(new Key(graph, id, owner));
        if (previous != null) {
            if (!previous.graph.equals(graph) || !previous.owner.equals(owner)) throw conflict();
            if (!previous.path.equals(path)) throw conflict();
            return snapshot(previous);
        }
        if (admission != null && !admission.accepting() && !(registered && admission.state() == WorkAdmission.State.DRAINING && admission.existingReachable()))
            throw new Failure(503, "CLUSTER_NOT_ACCEPTING", "实例正在排空或暂不可接收新工作");
        if (entries.size() >= maximum)
            throw new Failure(503, "EXECUTION_REGISTRY_FULL", "HTTP执行状态账本已满，请稍后显式创建新执行");
        var entry = new Entry(id, graph, path, owner, clock.getAsLong());
        entry.confirmed = !registered;
        entries.put(new Key(graph, id, owner), entry);
        return snapshot(entry);
    }

    public synchronized boolean confirmed(String graph, String id, String owner) {
        var entry = entries.get(new Key(graph, id, owner));
        return entry != null && entry.confirmed;
    }

    public synchronized void confirm(String graph, String id, String owner) {
        require(graph, id, owner).confirmed = true;
    }

    public synchronized Status status(String graph, String id, String owner) {
        cleanup();
        return snapshot(require(graph, id, owner));
    }

    /**
     * 与状态使用同一主体/图隔离和保留期；读取摘要不重跑查询，也不读取Doris。
     */
    public synchronized Summary summary(String graph, String id, String owner) {
        cleanup();
        var entry = require(graph, id, owner);
        return new Summary(snapshot(entry), entry.cancellation.summary());
    }

    /**
     * RESERVED可直接取消；RUNNING只确认已发出取消请求，最终状态由执行和资源清理结果共同决定。
     */
    public Status cancel(String graph, String id, String owner) {
        Entry entry;
        synchronized (this) {
            cleanup();
            entry = require(graph, id, owner);
            if (entry.state == State.RESERVED) {
                entry.cancellation.cancel();
                finish(entry, State.CANCELLED, "QUERY_CANCELLED");
                return snapshot(entry);
            }
            if (entry.state != State.RUNNING && entry.state != State.CANCEL_REQUESTED) return snapshot(entry);
            entry.state = State.CANCEL_REQUESTED;
        }
        // JDBC取消在已有异步任务中执行；不在账本锁内调度，避免阻塞其他查询状态读取。
        entry.cancellation.cancel();
        synchronized (this) {
            return snapshot(entry);
        }
    }

    /**
     * 原标识只允许从RESERVED进入一次RUNNING；成功响应丢失也不能用同一标识再次执行业务查询。
     */
    public <T> T run(String graph, String id, String owner, String path, Work<T> work) throws IOException, SQLException {
        if (id == null) {
            if (admission != null && !admission.accepting())
                throw new Failure(503, "CLUSTER_NOT_ACCEPTING", "实例正在排空或暂不可接收新工作");
            return work.execute(new QueryCancellation());
        }
        Entry entry;
        synchronized (this) {
            cleanup();
            entry = require(graph, id, owner);
            if (!entry.path.equals(path)) throw conflict();
            if (entry.state == State.CANCELLED || entry.state == State.EXPIRED)
                throw new Failure(409, "EXECUTION_NOT_RUNNABLE", "执行已取消或预留已过期，请使用新的标识显式重试");
            if (!entry.confirmed)
                throw new Failure(409, "EXECUTION_RESERVATION_PENDING", "预留尚未完成共享归属确认，请按原标识读取或完成预留，不能执行查询");
            if (entry.state != State.RESERVED) throw conflict();
            if (closing) throw new Failure(503, "EXECUTION_SERVICE_STOPPING", "服务正在关闭");
            entry.cancellation.enableDiagnostics();
            entry.state = State.RUNNING;
            entry.startedAt = Instant.now().toString();
        }
        try {
            entry.cancellation.check();
            T value = work.execute(entry.cancellation);
            synchronized (this) {
                if (entry.state == State.CANCEL_REQUESTED || entry.cancellation.isCancelled()) {
                    finish(entry, entry.cancellation.cancellationFailed() ? State.CANCEL_UNCONFIRMED : State.CANCELLED, "QUERY_CANCELLED");
                    throw entry.cancellation.cancelledError();
                }
                finish(entry, State.SUCCEEDED, null);
                return value;
            }
        } catch (IOException | SQLException | RuntimeException | Error error) {
            synchronized (this) {
                if (entry.state == State.RUNNING || entry.state == State.CANCEL_REQUESTED) {
                    boolean cancelled = QueryFailure.classify(error,
                            entry.state == State.CANCEL_REQUESTED || entry.cancellation.isCancelled())
                            == QueryFailure.Kind.CANCELLED;
                    finish(entry, cancelled ? (entry.cancellation.cancellationFailed() ? State.CANCEL_UNCONFIRMED : State.CANCELLED) : State.FAILED, cancelled ? "QUERY_CANCELLED" : code(error));
                }
            }
            throw error;
        }
    }

    private static String code(Throwable error) {
        String common = switch (QueryFailure.classify(error, false)) {
            case CANCELLED -> "QUERY_CANCELLED";
            case TRAVERSAL_LIMIT -> "TRAVERSAL_LIMIT";
            case RESULT_LIMIT -> "RESULT_LIMIT";
            case BUSY -> "QUERY_BUSY";
            case TIMEOUT -> "QUERY_TIMEOUT";
            case DORIS_ERROR -> "DORIS_ERROR";
            default -> null;
        };
        if (common != null) return common;
        if (error instanceof MetadataFailure m) return m.reason().name();
        if (error instanceof QueryAssets.ReviewRequired) return "QUERY_ASSET_REVIEW_REQUIRED";
        if (error instanceof QueryAssets.RevisionExpired) return "QUERY_REVISION_EXPIRED";
        if (error instanceof ElementLookup.NotFound) return "ELEMENT_NOT_FOUND";
        if (error instanceof IllegalArgumentException) return "INVALID_QUERY";
        if (error instanceof IOException) return "IO_ERROR";
        return "EXECUTION_ERROR";
    }

    private void finish(Entry entry, State state, String error) {
        entry.cancellation.finishDiagnostics(state == State.SUCCEEDED ? "success" : state == State.FAILED ? "error" : "cancelled", error);
        entry.state = state;
        entry.errorCode = error;
        entry.finishedAt = Instant.now().toString();
        entry.terminalAt = clock.getAsLong();
    }

    private Entry require(String graph, String id, String owner) {
        MappingStore.validateGraph(graph);
        SchemaPublication.validateId(id);
        var entry = entries.get(new Key(graph, id, owner));
        if (entry == null || !entry.graph.equals(graph) || !entry.owner.equals(owner))
            throw new Failure(404, "EXECUTION_NOT_FOUND", "执行标识不存在、已过期或不属于当前服务实例");
        return entry;
    }

    private Status snapshot(Entry e) {
        return new Status(instance, e.id, e.graph, e.path, e.state, e.createdAt, e.startedAt, e.finishedAt, e.errorCode);
    }

    // 只过期尚未执行的预留并清理到期终态；活跃查询不会因保留期耗尽被驱逐，否则取消将失去目标。
    private void cleanup() {
        long now = clock.getAsLong();
        var iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.state == State.RESERVED && now - entry.created >= reservationNanos)
                finish(entry, State.EXPIRED, "EXECUTION_EXPIRED");
            if (entry.finishedAt != null && now - entry.terminalAt >= retentionNanos) iterator.remove();
        }
    }

    private static Failure conflict() {
        return new Failure(409, "EXECUTION_CONFLICT", "执行标识已使用或绑定其他请求，不能重复执行");
    }

    public static void validatePath(String graph, String path) {
        if (path == null || path.length() > 512) throw new IllegalArgumentException("执行路径不合法");
        String uuid = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
        String base = "/workbench/api/graphs/" + graph;
        if (path.equals("/graphs/" + graph + "/query") || path.equals(base + "/exploration/vertex") || path.equals(base + "/exploration/neighbors") || path.equals(base + "/exploration/path") || path.matches(base + "/queries/" + uuid + "/execute")
                || path.matches(base + "/dashboards/(default|" + uuid + ")/cards/[A-Za-z0-9_-]{1,64}/(execute|upgrade/trial)"))
            return;
        throw new IllegalArgumentException("只能预留本图的只读查询、查询资产执行或绑定卡片执行路径");
    }

    /**
     * 容器关闭事件先置位取消，不等到Web优雅关闭等待在途HTTP完成后才开始取消。
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    public void contextClosing(org.springframework.context.event.ContextClosedEvent event) {
        if (event.getApplicationContext().containsLocalBean("httpExecutions")) close();
    }

    @PreDestroy
    public void close() {
        List<Entry> active;
        synchronized (this) {
            closing = true;
            active = entries.values().stream().filter(e -> e.state == State.RUNNING || e.state == State.CANCEL_REQUESTED).toList();
            for (var e : active) e.state = State.CANCEL_REQUESTED;
            for (var e : entries.values())
                if (e.state == State.RESERVED) {
                    e.cancellation.cancel();
                    finish(e, State.CANCELLED, "QUERY_CANCELLED");
                }
        }
        for (var entry : active) entry.cancellation.cancel();
    }
}
