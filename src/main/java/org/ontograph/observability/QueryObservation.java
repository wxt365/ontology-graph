package org.ontograph.observability;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.*;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPath;
import org.ontograph.executor.frontier.VariablePath;
import org.ontograph.executor.sql.Query;
import org.ontograph.executor.sql.FixedPathSql;
import org.ontograph.planner.Compiler;
import org.ontograph.service.GraphService;

/**
 * 请求级执行观测，显式随取消上下文传递，不依赖工作线程或 ThreadLocal。
 */
public final class QueryObservation {
    public enum Mode {UNKNOWN, SQL, FRONTIER, SHORTEST, REACHABILITY, SIMILARITY, CYCLE}

    public enum Stage {COMPILE, ACQUIRE, EXECUTE, NORMALIZE, RELEASE}

    /** 仅记录成功借连接和成功语句的子阶段。首行包括执行等待，空结果以首次EOF为界。 */
    public enum JdbcStage {BORROW, FIRST, DRAIN}

    public void borrowed(long startedNanos) {
        if (metrics != null) metrics.recordJdbc(JdbcStage.BORROW, System.nanoTime() - startedNanos);
    }

    public enum Work {SEEDS, STATES, LAYERS, NEIGHBORS, CANDIDATES}

    public static final QueryObservation NONE = new QueryObservation();

    final QueryMetrics metrics;
    final String requestId;
    final long version;
    final String fingerprint;
    final long started;
    final long summaryStartedNanos;
    final AtomicLong sqlAttempts = new AtomicLong(), sqlExecutions = new AtomicLong(), sqlRows = new AtomicLong();
    final AtomicInteger sqlActive = new AtomicInteger(), frontierPeak = new AtomicInteger();
    final AtomicLongArray work = new AtomicLongArray(Work.values().length);
    final AtomicLongArray phaseNanos = new AtomicLongArray(Stage.values().length);
    final AtomicBoolean cancelled = new AtomicBoolean(), finished = new AtomicBoolean();
    public volatile Mode mode = Mode.UNKNOWN;
    volatile Stage stage;
    volatile long stageStarted;
    private volatile boolean details;
    private QueryCancellation detailContext;
    private long preparationNanos;
    private volatile String reason = "NOT_SELECTED";
    private volatile Stage failureStage;
    private final java.util.List<LayerCall> layers = new java.util.ArrayList<>();
    private long layerSequence, failedLayer;
    private long adjacencyRows, adjacencyCalls;
    private LayerCall activeLayer;
    private long backfillNanos;
    private boolean backfillMeasured;
    private QuerySummary.Failure failure;
    private long statementSequence, omittedStatements;
    private final java.util.List<QuerySummary.Statement> statements = new java.util.ArrayList<>();

    private QueryObservation() {
        metrics = null;
        requestId = "none";
        fingerprint = "none";
        version = 0;
        started = 0;
        summaryStartedNanos = 0;
    }

    QueryObservation(QueryMetrics metrics, long version, String cypher) {
        this.metrics = metrics;
        this.version = version;
        requestId = UUID.randomUUID().toString();
        fingerprint = QueryMetrics.fingerprint(cypher);
        summaryStartedNanos = System.nanoTime();
        started = metrics.start();
    }

    public String requestId() {
        return requestId;
    }

    static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    public synchronized void mode(Compiler.Execution execution) {
        if (metrics != null) {
            mode = execution instanceof VariablePath ? Mode.FRONTIER : execution instanceof ShortestPath ? Mode.SHORTEST : Mode.SQL;
            reason = execution instanceof VariablePath path
                    ? path.segments().stream().anyMatch(VariablePath.Segment::variable) ? "VARIABLE_RELATIONSHIP"
                      : !path.listRules().isEmpty() ? "LIST_PREDICATE" : "DEEP_FIXED_PATTERN"
                    : execution instanceof ShortestPath ? "SHORTEST_HOPS"
                      : execution instanceof FixedPathSql ? "ANCHORED_FIXED_SQL" : "FIXED_UP_TO_THREE_SEGMENTS";
        }
    }

    /** 固定模式和理由，不把起点或关系名作为指标标签。 */
    public synchronized void reachability() {
        if (metrics != null) {
            mode = Mode.REACHABILITY;
            reason = "MULTI_SOURCE_REACHABILITY";
        }
    }

    /** 固定低基数模式，不将业务标签或节点身份放入指标。 */
    public synchronized void localAnalysis(boolean similarity) {
        mode = similarity ? Mode.SIMILARITY : Mode.CYCLE;
        reason = similarity ? "BOUNDED_JACCARD" : "INDUCED_DEPENDENCY_CYCLE";
    }

    public synchronized void weightedPath() {
        if (metrics == null) return;
        mode = Mode.SHORTEST;
        reason = "WEIGHTED_DIJKSTRA";
    }

    public enum WeightedStage {LOAD, VALIDATE, SEARCH, RECOVER}

    public void weightedDuration(WeightedStage stage, long nanos) {
        if (metrics != null) metrics.weightedDuration(stage, nanos);
    }

    public synchronized void exploration(Mode mode) {
        this.mode = mode;
        reason = mode == Mode.SHORTEST ? "EXPLORATION_SHORTEST_HOPS" : "EXPLORATION_DIRECT_READ";
    }

    public void enableDetails(QueryCancellation context) {
        if (metrics != null) {
            detailContext = context;
            preparationNanos = context.preparationNanos(summaryStartedNanos);
            details = true;
        }
    }

    public synchronized LayerCall layer(int segment, int depth, long inputs, boolean grouped) {
        if (!details) return LayerCall.NONE;
        var call = new LayerCall(this, ++layerSequence, segment, depth, inputs, grouped);
        activeLayer = call;
        if (layers.size() < metrics.diagnosticLimits.maxDetailLayers()) layers.add(call);
        return call;
    }

    public synchronized Backfill backfill() {
        return details ? new Backfill(this) : Backfill.NONE;
    }

    public synchronized void failed(Throwable error, QueryMetrics.Outcome outcome) {
        if (!details) return;
        QuerySummary.Limit limit = error instanceof Query.TraversalLimit t ? t.limit() : error instanceof Query.ResultLimit r ? r.limit()
                                                                                         : error instanceof Query.ExecutionTimeout t ? t.limit() : null;
        failure = new QuerySummary.Failure(QueryObservation.label(outcome), failureStage == null ? "service" : label(failureStage), failedLayer == 0 ? null : failedLayer, limit);
    }

    public synchronized QuerySummary summary(QueryMetrics.Outcome outcome, GraphService.Result result) {
        if (!details) return null;
        long now = metrics.now();
        var phases = new java.util.LinkedHashMap<>(stageMillis());
        phases.put("preparation", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(preparationNanos));
        var current = stage;
        if (current != null)
            phases.merge(label(current), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0, now - stageStarted)), Long::sum);
        var actualWork = new java.util.LinkedHashMap<>(work());
        var liveLayer = activeLayer == null ? null : activeLayer.snapshot();
        actualWork.put("adjacency_jdbc_rows", adjacencyRows + (liveLayer == null ? 0 : liveLayer.adjacencyRecords()));
        actualWork.put("adjacency_sql_calls", adjacencyCalls + (liveLayer == null ? 0 : liveLayer.adjacencyBatches()));
        var failureValue = failure;
        if (failureValue == null && outcome != null && outcome != QueryMetrics.Outcome.SUCCESS)
            failureValue = new QuerySummary.Failure(label(outcome), failureStage == null ? "service" : label(failureStage), failedLayer == 0 ? null : failedLayer, null);
        return new QuerySummary(version, label(mode), reason, outcome == null ? "running" : label(outcome),
                current == null ? "service" : label(current), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0, now - started) + preparationNanos), phases,
                backfillMeasured ? java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(backfillNanos) : null,
                detailContext.diagnosticAttempts(), detailContext.diagnosticExecutions(), detailContext.diagnosticRows(), actualWork, layers.stream().map(LayerCall::snapshot).toList(),
                Math.max(0, layerSequence - layers.size()), failureValue, result == null ? null : (long) result.rows().size(), result == null ? null : result.truncated(),
                null, 0, "NOT_COLLECTED", statements, omittedStatements, requestId);
    }

    /**
     * 层范围内只有邻接SQL；差分同时包含失败批次已调用/已读取的工作量。
     */
    public static final class LayerCall implements AutoCloseable {
        static final LayerCall NONE = new LayerCall();
        private final QueryObservation owner;
        private final long sequence, inputs, initialSql, initialRows;
        private final int segment, depth;
        private final boolean grouped;
        private boolean success, closed, found;
        private long batches, records;

        private LayerCall() {
            owner = null;
            sequence = inputs = initialSql = initialRows = segment = depth = 0;
            grouped = false;
        }

        public LayerCall(QueryObservation owner, long sequence, int segment, int depth, long inputs, boolean grouped) {
            this.owner = owner;
            this.sequence = sequence;
            this.segment = segment;
            this.depth = depth;
            this.inputs = inputs;
            this.grouped = grouped;
            initialSql = owner.sqlExecutions.get();
            initialRows = owner.sqlRows.get();
        }

        public void success() {
            if (owner != null) synchronized (owner) {
                success = true;
            }
        }

        public void targetFound() {
            if (owner != null) synchronized (owner) {
                found = true;
                success = true;
            }
        }

        QuerySummary.Layer snapshot() {
            return new QuerySummary.Layer(sequence, segment, depth, inputs, grouped ? "BFS_GROUPED_RECORDS" : "EDGE_RECORDS",
                    closed ? batches : owner.sqlExecutions.get() - initialSql, closed ? records : owner.sqlRows.get() - initialRows, closed && success, found);
        }

        @Override
        public void close() {
            if (owner != null) synchronized (owner) {
                if (closed) return;
                batches = owner.sqlExecutions.get() - initialSql;
                records = owner.sqlRows.get() - initialRows;
                closed = true;
                owner.adjacencyCalls += batches;
                owner.adjacencyRows += records;
                if (owner.activeLayer == this) owner.activeLayer = null;
                if (!success) owner.failedLayer = sequence;
            }
        }
    }

    /**
     * 回填时间是execute的子项，只测实际属性回填SQL及读取，不能再加到总耗时。
     */
    public static final class Backfill implements AutoCloseable {
        static final Backfill NONE = new Backfill();
        private final QueryObservation owner;
        private final long started;

        private Backfill() {
            owner = null;
            started = 0;
        }

        public Backfill(QueryObservation owner) {
            this.owner = owner;
            started = owner.metrics.now();
        }

        @Override
        public void close() {
            if (owner != null) synchronized (owner) {
                owner.backfillMeasured = true;
                owner.backfillNanos += Math.max(0, owner.metrics.now() - started);
            }
        }
    }

    public Phase phase(Stage value) {
        return metrics == null ? Phase.NONE : new Phase(this, value);
    }

    public StatementCall statement() {
        return metrics == null ? StatementCall.NONE : new StatementCall(this);
    }

    public StatementCall statement(QueryCancellation context) {
        return metrics == null && !context.diagnosticsEnabled() ? StatementCall.NONE : new StatementCall(this, context);
    }

    private synchronized long statementSequence() {
        return ++statementSequence;
    }

    private synchronized void statementClosed(long sequence, Long layer, long elapsedNanos, long rows,
                                               int timeoutSeconds, boolean executed, boolean success, String failureCode,
                                               boolean sourceCorrelated) {
        if (!details) return;
        var value = new QuerySummary.Statement(sequence, layer,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0, elapsedNanos)),
                rows, timeoutSeconds, executed, success, failureCode, sourceCorrelated);
        if (statements.size() < metrics.diagnosticLimits.maxDetailStatements()) statements.add(value);
        else omittedStatements++;
    }

    public CancellationCall cancellation() {
        return metrics == null ? CancellationCall.NONE : new CancellationCall(this);
    }

    public void cancellationRequested() {
        if (metrics != null && !finished.get() && cancelled.compareAndSet(false, true))
            metrics.cancelRequested.increment();
    }

    public void add(Work value, long amount) {
        if (metrics != null) work.addAndGet(value.ordinal(), amount);
    }

    public void frontier(int size) {
        if (metrics != null) frontierPeak.accumulateAndGet(size, Math::max);
    }

    Map<String, Long> work() {
        var result = new java.util.LinkedHashMap<String, Long>();
        for (var value : Work.values()) result.put(label(value), work.get(value.ordinal()));
        return Map.copyOf(result);
    }

    Map<String, Long> stageMillis() {
        var result = new java.util.LinkedHashMap<String, Long>();
        for (var value : Stage.values())
            result.put(label(value), java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(phaseNanos.get(value.ordinal())));
        return Map.copyOf(result);
    }

    /**
     * 正常离开必须显式标记成功，异常退出不能把失败阶段计为成功。
     */
    public static final class Phase implements AutoCloseable {
        static final Phase NONE = new Phase();
        private final QueryObservation owner;
        private final Stage stage;
        private final long started;
        private boolean success, closed;

        private Phase() {
            owner = null;
            stage = null;
            started = 0;
        }

        public Phase(QueryObservation owner, Stage stage) {
            this.owner = owner;
            this.stage = stage;
            started = owner.metrics.now();
            owner.stageStarted = started;
            owner.stage = stage;
            owner.metrics.stageActive.get(stage).incrementAndGet();
        }

        public void success() {
            if (owner != null) success = true;
        }

        @Override
        public void close() {
            if (owner == null || closed) return;
            closed = true;
            owner.metrics.stageActive.get(stage).decrementAndGet();
            long elapsed = Math.max(0, owner.metrics.now() - started);
            owner.phaseNanos.addAndGet(stage.ordinal(), elapsed);
            owner.metrics.recordStage(stage, success, elapsed);
            if (!success && owner.failureStage == null) owner.failureStage = stage;
            owner.stage = null;
        }
    }

    /**
     * 一个计划的 JDBC 尝试涵盖 prepare、绑定、执行、读取和资源关闭。
     */
    public static final class StatementCall implements AutoCloseable {
        public static final StatementCall NONE = new StatementCall();
        private final QueryObservation owner;
        private final QueryCancellation context;
        private final long started;
        private final long sequence;
        private final Long layer;
        private long rows;
        private int timeoutSeconds;
        private String failureCode;
        private boolean executed, success, closed, sourceCorrelated;
        private long executingAt, firstAt, drainedAt;

        public void firstResponse() {
            if (owner != null) firstAt = owner.metrics.now();
        }

        public void drained() {
            if (owner != null) drainedAt = owner.metrics.now();
        }

        private StatementCall() {
            owner = null;
            context = null;
            started = 0;
            sequence = 0;
            layer = null;
        }

        public StatementCall(QueryObservation owner) {
            this(owner, null);
        }

        public StatementCall(QueryObservation owner, QueryCancellation context) {
            this.owner = owner.metrics == null ? null : owner;
            this.context = context;
            started = this.owner == null ? 0 : owner.metrics.now();
            sequence = this.owner == null || !owner.details ? 0 : owner.statementSequence();
            layer = this.owner == null || !owner.details || owner.activeLayer == null ? null : owner.activeLayer.sequence;
            if (context != null) context.diagnosticAttempt();
            if (this.owner != null) {
                owner.sqlAttempts.incrementAndGet();
                owner.sqlActive.incrementAndGet();
                owner.metrics.statementsActive.incrementAndGet();
            }
        }

        public void executing() {
            if (context != null) context.diagnosticExecuting();
            if (owner != null) {
                executingAt = owner.metrics.now();
                executed = true;
                owner.sqlExecutions.incrementAndGet();
                owner.metrics.sqlExecutions.increment();
            }
        }

        /** 仅诊断请求追加无业务信息的关联注释；不增加SQL往返或修改参数。 */
        public String diagnosticSql(String sql, int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            sourceCorrelated = owner != null && owner.details && owner.metrics.diagnosticLimits.sqlCorrelationEnabled();
            return sourceCorrelated ? "/*ontograph:" + owner.requestId + ":" + sequence + "*/ " + sql : sql;
        }

        public void failed(Throwable error) {
            if (owner != null && owner.details)
                failureCode = label(QueryMetrics.outcome(error, owner.cancelled.get()));
        }

        public void row() {
            if (context != null) context.diagnosticRow();
            if (owner != null) {
                rows++;
                owner.sqlRows.incrementAndGet();
            }
        }

        public void success() {
            if (owner != null) success = true;
        }

        @Override
        public void close() {
            if (owner == null || closed) return;
            closed = true;
            owner.sqlActive.decrementAndGet();
            owner.metrics.statementsActive.decrementAndGet();
            owner.metrics.recordStatement(success, rows, owner.metrics.now() - started);
            if (success && executed && drainedAt != 0) {
                owner.metrics.recordJdbc(JdbcStage.FIRST, firstAt - executingAt);
                owner.metrics.recordJdbc(JdbcStage.DRAIN, drainedAt - firstAt);
            }
            if (owner.details)
                owner.statementClosed(sequence, layer, owner.metrics.now() - started, rows,
                        timeoutSeconds, executed, success, failureCode, sourceCorrelated);
        }
    }

    /**
     * 取消总时长包含调度和等待语句退出，不能将 cancel 返回等同于 Doris 已停止查询。
     */
    public static final class CancellationCall implements AutoCloseable {
        static final CancellationCall NONE = new CancellationCall();
        private final QueryObservation owner;
        private final long started;
        private boolean failed;
        private final AtomicBoolean closed = new AtomicBoolean();

        private CancellationCall() {
            owner = null;
            started = 0;
        }

        public CancellationCall(QueryObservation owner) {
            this.owner = owner;
            started = owner.metrics.now();
            owner.metrics.cancellationsActive.incrementAndGet();
        }

        public void attempt() {
            if (owner != null) owner.metrics.cancelAttempts.increment();
        }

        public void failed() {
            if (owner != null) failed = true;
        }

        @Override
        public void close() {
            if (owner == null || !closed.compareAndSet(false, true)) return;
            owner.metrics.cancellationsActive.decrementAndGet();
            owner.metrics.recordCancellation(failed, owner.metrics.now() - started);
        }
    }
}
