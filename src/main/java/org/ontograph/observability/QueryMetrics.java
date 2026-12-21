package org.ontograph.observability;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import org.ontograph.executor.QueryFailure;
import org.ontograph.service.GraphService;

/**
 * REST 与 Bolt 共用的执行观测；标签取有限枚举，不使用图名、查询或参数制造高基数指标。
 */
@Component
@org.springframework.boot.context.properties.EnableConfigurationProperties(QueryDiagnosticLimits.class)
public final class QueryMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(QueryMetrics.class);

    public enum Outcome {SUCCESS, INVALID, BUSY, CANCELLED, TIMEOUT, RESULT_LIMIT, TRAVERSAL_LIMIT, DORIS_ERROR, ERROR}

    private final MeterRegistry registry;
    private final long slowQueryMs;
    final QueryDiagnosticLimits diagnosticLimits;
    private final MetadataMetrics metadata;
    private final AtomicInteger inflight = new AtomicInteger();
    private final EnumMap<Outcome, Timer> durations = new EnumMap<>(Outcome.class);
    private final Counter returnedRows;
    private final Counter truncated;
    private final EnumMap<QueryObservation.Mode, EnumMap<Outcome, Timer>> executionDurations = new EnumMap<>(QueryObservation.Mode.class);
    final EnumMap<QueryObservation.Stage, AtomicInteger> stageActive = new EnumMap<>(QueryObservation.Stage.class);
    private final EnumMap<QueryObservation.Stage, Map<Boolean, Timer>> stageDurations = new EnumMap<>(QueryObservation.Stage.class);
    private final EnumMap<QueryObservation.Work, Counter> work = new EnumMap<>(QueryObservation.Work.class);
    private final EnumMap<QueryObservation.Mode, DistributionSummary> peaks = new EnumMap<>(QueryObservation.Mode.class);
    final AtomicInteger statementsActive = new AtomicInteger(), cancellationsActive = new AtomicInteger();
    final Counter sqlExecutions, cancelRequested, cancelAttempts;
    private final Counter sqlRows;
    private final EnumMap<QueryObservation.JdbcStage, Timer> jdbcDurations = new EnumMap<>(QueryObservation.JdbcStage.class);
    private final Map<Boolean, Timer> statementDurations, cancellationDurations;
    private final Map<String, QueryObservation> active = new ConcurrentHashMap<>();
    private final Semaphore diagnosticSlots = new Semaphore(128);

    public QueryMetrics(MeterRegistry registry, long slowQueryMs) {
        this(registry, slowQueryMs, QueryDiagnosticLimits.DEFAULT);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public QueryMetrics(MeterRegistry registry, @Value("${graph.slow-query-threshold-ms:1000}") long slowQueryMs,
            QueryDiagnosticLimits diagnosticLimits) {
        this.diagnosticLimits = Objects.requireNonNull(diagnosticLimits);
        if (slowQueryMs < 0) throw new IllegalArgumentException("graph.slow-query-threshold-ms 不能小于 0");
        this.registry = registry;
        this.slowQueryMs = slowQueryMs;
        metadata = new MetadataMetrics(registry, slowQueryMs);
        Gauge.builder("ontograph.query.inflight", inflight, AtomicInteger::get)
                .description("进入共用执行服务且尚未结束的查询数，含编译及借连接阶段").register(registry);
        for (var outcome : Outcome.values()) {
            durations.put(outcome, Timer.builder("ontograph.query.duration")
                    .description("共用执行服务的查询耗时，不包含驱动拉取及网络传输")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT)).register(registry));
        }
        returnedRows = Counter.builder("ontograph.query.rows").description("执行服务成功返回的行数").register(registry);
        truncated = Counter.builder("ontograph.query.truncated").description("成功结果达到行数上限而截断的次数").register(registry);
        for (var mode : QueryObservation.Mode.values()) {
            var timers = new EnumMap<Outcome, Timer>(Outcome.class);
            for (var outcome : Outcome.values())
                timers.put(outcome, Timer.builder("ontograph.query.execution.duration")
                        .description("按执行方式划分的服务总耗时，直方图用于跨实例计算分位数")
                        .tag("mode", QueryObservation.label(mode)).tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                        .minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(60))
                        .publishPercentileHistogram().register(registry));
            executionDurations.put(mode, timers);
            peaks.put(mode, DistributionSummary.builder("ontograph.query.frontier.peak")
                    .description("每次查询的最大前沿宽度；路径枚举按状态数、最短搜索按顶点数")
                    .tag("mode", QueryObservation.label(mode)).register(registry));
        }
        for (var stage : QueryObservation.Stage.values()) {
            var count = new AtomicInteger();
            stageActive.put(stage, count);
            Gauge.builder("ontograph.query.stage.active", count, AtomicInteger::get).tag("stage", QueryObservation.label(stage)).register(registry);
            stageDurations.put(stage, Map.of(true, stageTimer(stage, true), false, stageTimer(stage, false)));
        }
        for (var kind : QueryObservation.Work.values())
            work.put(kind, Counter.builder("ontograph.query.work")
                    .description("查询已完成的种子、状态、层、邻接和候选工作量，失败查询也保留已发生的部分")
                    .tag("kind", QueryObservation.label(kind)).register(registry));
        Gauge.builder("ontograph.doris.statements.active", statementsActive, AtomicInteger::get).register(registry);
        Gauge.builder("ontograph.doris.cancellations.active", cancellationsActive, AtomicInteger::get).register(registry);
        sqlExecutions = registry.counter("ontograph.doris.executions");
        sqlRows = registry.counter("ontograph.doris.rows");
        cancelRequested = registry.counter("ontograph.doris.cancellations.requested");
        cancelAttempts = registry.counter("ontograph.doris.cancellations.attempts");
        for (var stage : QueryObservation.JdbcStage.values())
            jdbcDurations.put(stage, registry.timer("ontograph.doris.jdbc.duration", "stage", QueryObservation.label(stage)));
        statementDurations = Map.of(true, timer("ontograph.doris.statement.duration", true), false, timer("ontograph.doris.statement.duration", false));
        cancellationDurations = Map.of(true, timer("ontograph.doris.cancellation.duration", true), false, timer("ontograph.doris.cancellation.duration", false));
    }

    /**
     * 与查询共用注册表及慢操作阈值，元数据指标独立计数，不进入Cypher活跃摘要。
     */
    public MetadataMetrics metadata() {
        return metadata;
    }

    private Timer stageTimer(QueryObservation.Stage stage, boolean success) {
        return Timer.builder("ontograph.query.stage.duration").tag("stage", QueryObservation.label(stage))
                .tag("outcome", success ? "success" : "error").register(registry);
    }

    void weightedDuration(QueryObservation.WeightedStage stage, long nanos) {
        registry.timer("ontograph.weighted.duration", "stage", QueryObservation.label(stage))
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    private Timer timer(String name, boolean success) {
        return Timer.builder(name).tag("outcome", success ? "success" : "error").register(registry);
    }

    long now() {
        return registry.config().clock().monotonicTime();
    }

    void recordStage(QueryObservation.Stage stage, boolean success, long nanos) {
        stageDurations.get(stage).get(success).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    void recordJdbc(QueryObservation.JdbcStage stage, long nanos) {
        jdbcDurations.get(stage).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    void recordStatement(boolean success, long rows, long nanos) {
        statementDurations.get(success).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
        sqlRows.increment(rows);
    }

    void recordCancellation(boolean failed, long nanos) {
        cancellationDurations.get(!failed).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    public QueryObservation observe(long version, String cypher) {
        var observation = new QueryObservation(this, version, cypher);
        if (diagnosticSlots.tryAcquire()) active.put(observation.requestId, observation);
        return observation;
    }

    public void finish(QueryObservation observation, Outcome outcome, GraphService.Result result, String cypher) {
        if (!observation.finished.compareAndSet(false, true)) return;
        if (active.remove(observation.requestId, observation)) diagnosticSlots.release();
        for (var kind : QueryObservation.Work.values()) work.get(kind).increment(observation.work.get(kind.ordinal()));
        peaks.get(observation.mode).record(observation.frontierPeak.get());
        finish(observation.started, outcome, result, observation.version, cypher, observation);
    }

    /**
     * 活跃摘要有固定容量，不含原文、参数、图名、用户或 Doris 地址。读取是弱一致观测。
     */
    public record ActiveQuery(String requestId, long schemaVersion, String fingerprint, String mode, String stage,
                              long elapsedMs, long stageElapsedMs, boolean cancelled, boolean jdbcActive,
                              long sqlAttempts, long sqlExecutions, long sqlRows, int frontierPeak,
                              Map<String, Long> work,
                              Map<String, Long> stageMs) {
    }

    public record ActiveQueries(int total, int tracked, boolean truncated, List<ActiveQuery> queries) {
    }

    public ActiveQueries activeQueries() {
        long now = now();
        var values = new ArrayList<ActiveQuery>();
        for (var query : active.values()) {
            var stage = query.stage;
            values.add(new ActiveQuery(query.requestId, query.version, query.fingerprint, QueryObservation.label(query.mode),
                    stage == null ? "service" : QueryObservation.label(stage), millis(now - query.started),
                    stage == null ? 0 : millis(now - query.stageStarted), query.cancelled.get(), query.sqlActive.get() > 0,
                    query.sqlAttempts.get(), query.sqlExecutions.get(), query.sqlRows.get(), query.frontierPeak.get(), query.work(), query.stageMillis()));
        }
        values.sort(Comparator.comparingLong(ActiveQuery::elapsedMs).reversed().thenComparing(ActiveQuery::requestId));
        int total = inflight.get();
        return new ActiveQueries(total, values.size(), total > values.size(), List.copyOf(values));
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, nanos));
    }

    long start() {
        inflight.incrementAndGet();
        return registry.config().clock().monotonicTime();
    }

    public void finish(long started, Outcome outcome, GraphService.Result result, long version, String cypher) {
        finish(started, outcome, result, version, cypher, null);
    }

    private void finish(long started, Outcome outcome, GraphService.Result result, long version, String cypher, QueryObservation observation) {
        inflight.decrementAndGet();
        long elapsed = Math.max(0, registry.config().clock().monotonicTime() - started);
        durations.get(outcome).record(elapsed, TimeUnit.NANOSECONDS);
        var mode = observation == null ? QueryObservation.Mode.UNKNOWN : observation.mode;
        executionDurations.get(mode).get(outcome).record(elapsed, TimeUnit.NANOSECONDS);
        int rows = result == null ? 0 : result.rows().size();
        boolean cut = result != null && result.truncated();
        if (outcome == Outcome.SUCCESS) {
            returnedRows.increment(rows);
            if (cut) truncated.increment();
        }
        long millis = TimeUnit.NANOSECONDS.toMillis(elapsed);
        if (slowQueryMs > 0 && millis >= slowQueryMs) {
            // 不输出原文、参数、图名、数据库地址或异常消息；指纹仅用于关联完全相同的语句。
            LOG.warn("慢查询 requestId={} schemaVersion={} fingerprint={} outcome={} elapsedMs={} rows={} truncated={} mode={} sqlAttempts={} sqlExecutions={} sqlRows={} frontierPeak={} work={} stageMs={}",
                    observation == null ? UUID.randomUUID() : observation.requestId, version,
                    observation == null ? fingerprint(cypher) : observation.fingerprint, outcome.name().toLowerCase(Locale.ROOT), millis, rows, cut,
                    QueryObservation.label(mode), observation == null ? 0 : observation.sqlAttempts.get(), observation == null ? 0 : observation.sqlExecutions.get(),
                    observation == null ? 0 : observation.sqlRows.get(), observation == null ? 0 : observation.frontierPeak.get(),
                    observation == null ? Map.of() : observation.work(), observation == null ? Map.of() : observation.stageMillis());
        }
    }

    public static Outcome outcome(Throwable error, boolean cancelled) {
        return switch (QueryFailure.classify(error, cancelled)) {
            case CANCELLED -> Outcome.CANCELLED;
            case INVALID -> Outcome.INVALID;
            case BUSY -> Outcome.BUSY;
            case RESULT_LIMIT -> Outcome.RESULT_LIMIT;
            case TRAVERSAL_LIMIT -> Outcome.TRAVERSAL_LIMIT;
            case TIMEOUT -> Outcome.TIMEOUT;
            case DORIS_ERROR -> Outcome.DORIS_ERROR;
            case ERROR -> Outcome.ERROR;
        };
    }

    static String fingerprint(String cypher) {
        if (cypher == null) return "none";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cypher.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("运行环境缺少 SHA-256", error);
        }
    }
}
