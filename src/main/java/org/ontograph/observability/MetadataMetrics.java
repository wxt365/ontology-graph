package org.ontograph.observability;

import java.sql.SQLException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Doris元数据资源作用域的观测，不代表完整发布事务或质量报告的业务结论。
 */
public final class MetadataMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(MetadataMetrics.class);

    /**
     * 标签只接受固定枚举，禁止使用图名、表名或发布标识增加指标基数。
     */
    public enum Operation {
        PUBLISH, PUBLISH_MODEL, PREPARE_PUBLICATION, ROLLBACK, DRAFT_INSPECT,
        DRAFT_QUALITY, QUALITY_CHECK, CATALOG_TABLES, CATALOG_COLUMNS, PUBLICATION_REVIEW, SOURCE_ACCESS
    }

    public enum Stage {ADMISSION, ACQUIRE, EXECUTE, RELEASE}

    private final MeterRegistry registry;
    private final long slowMs;
    private final Map<Operation, AtomicInteger> active = new EnumMap<>(Operation.class);
    private final Map<Operation, Map<QueryMetrics.Outcome, Timer>> durations = new EnumMap<>(Operation.class);
    private final Map<Operation, Map<Stage, AtomicInteger>> stageActive = new EnumMap<>(Operation.class);
    private final Map<Operation, Map<Stage, Map<Boolean, Timer>>> stageDurations = new EnumMap<>(Operation.class);

    MetadataMetrics(MeterRegistry registry, long slowMs) {
        this.registry = registry;
        this.slowMs = slowMs;
        for (var operation : Operation.values()) {
            var count = new AtomicInteger();
            active.put(operation, count);
            Gauge.builder("ontograph.metadata.active", count, AtomicInteger::get)
                    .tag("operation", label(operation)).register(registry);
            var timers = new EnumMap<QueryMetrics.Outcome, Timer>(QueryMetrics.Outcome.class);
            for (var outcome : QueryMetrics.Outcome.values()) {
                timers.put(outcome, Timer.builder("ontograph.metadata.duration")
                        .tag("operation", label(operation)).tag("outcome", label(outcome)).register(registry));
            }
            durations.put(operation, timers);
            var counts = new EnumMap<Stage, AtomicInteger>(Stage.class);
            var stages = new EnumMap<Stage, Map<Boolean, Timer>>(Stage.class);
            for (var stage : Stage.values()) {
                var current = new AtomicInteger();
                counts.put(stage, current);
                Gauge.builder("ontograph.metadata.stage.active", current, AtomicInteger::get)
                        .tag("operation", label(operation)).tag("stage", label(stage)).register(registry);
                stages.put(stage, Map.of(
                        true, stageTimer(operation, stage, true),
                        false, stageTimer(operation, stage, false)));
            }
            stageActive.put(operation, counts);
            stageDurations.put(operation, stages);
        }
    }

    private Timer stageTimer(Operation operation, Stage stage, boolean success) {
        return Timer.builder("ontograph.metadata.stage.duration")
                .tag("operation", label(operation)).tag("stage", label(stage))
                .tag("outcome", success ? "success" : "error").register(registry);
    }

    public Scope start(Operation operation) {
        return new Scope(Objects.requireNonNull(operation));
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    /**
     * 单个调用线程持有作用域，连接关闭后再结束总计时；不保存请求正文或历史摘要。
     */
    public final class Scope implements AutoCloseable {
        private final Operation operation;
        // 标识只写日志，不成为指标标签；墙钟与单调时钟并存，用于识别休眠/校时现场。
        private final String operationId = UUID.randomUUID().toString();
        private final long started = registry.config().clock().monotonicTime();
        private final long wallStarted = registry.config().clock().wallTime();
        private final Map<Stage, Long> stageNanos = new EnumMap<>(Stage.class);
        private QueryMetrics.Outcome outcome = QueryMetrics.Outcome.ERROR;
        private Stage failureStage;
        private String sqlState = "none";
        private int vendorCode;
        private boolean releaseFailed;
        private boolean closed;

        private Scope(Operation operation) {
            this.operation = operation;
            active.get(operation).incrementAndGet();
        }

        public Phase phase(Stage stage) {
            return new Phase(Objects.requireNonNull(stage));
        }

        public void success() {
            outcome = QueryMetrics.Outcome.SUCCESS;
        }

        public void failed(Throwable error, boolean cancelled) {
            outcome = QueryMetrics.outcome(error, cancelled);
            if (error instanceof SQLException sql) {
                // SQLState和数字错误码用于定位；原异常文本可能包含表名、SQL或凭据，不能输出。
                String state = sql.getSQLState();
                sqlState = state != null && state.matches("[A-Za-z0-9]{5}") ? state : "none";
                vendorCode = sql.getErrorCode();
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            active.get(operation).decrementAndGet();
            long elapsed = Math.max(0, registry.config().clock().monotonicTime() - started);
            durations.get(operation).get(outcome).record(elapsed, TimeUnit.NANOSECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsed);
            boolean failed = outcome == QueryMetrics.Outcome.ERROR || outcome == QueryMetrics.Outcome.DORIS_ERROR
                    || outcome == QueryMetrics.Outcome.TIMEOUT || releaseFailed;
            if (failed || slowMs > 0 && elapsedMs >= slowMs) {
                long wallElapsedMs = registry.config().clock().wallTime() - wallStarted;
                var stageMs = new java.util.LinkedHashMap<String, Long>();
                stageNanos.forEach((stage, nanos) -> stageMs.put(label(stage), TimeUnit.NANOSECONDS.toMillis(nanos)));
                LOG.warn("Doris元数据操作 operation={} outcome={} elapsedMs={} failureStage={} "
                                + "sqlState={} vendorCode={} releaseFailed={} operationId={} "
                                + "wallElapsedMs={} clockGapMs={} stageMs={}",
                        label(operation), label(outcome), elapsedMs,
                        failureStage == null ? "none" : label(failureStage), sqlState, vendorCode, releaseFailed,
                        operationId, wallElapsedMs, wallElapsedMs - elapsedMs, stageMs);
            }
        }

        public final class Phase implements AutoCloseable {
            private final Stage stage;
            private final long started = registry.config().clock().monotonicTime();
            private boolean success;
            private boolean closed;

            private Phase(Stage stage) {
                this.stage = stage;
                stageActive.get(operation).get(stage).incrementAndGet();
            }

            public void success() {
                success = true;
            }

            @Override
            public void close() {
                if (closed) return;
                closed = true;
                stageActive.get(operation).get(stage).decrementAndGet();
                long elapsed = Math.max(0, registry.config().clock().monotonicTime() - started);
                stageNanos.merge(stage, elapsed, Long::sum);
                stageDurations.get(operation).get(stage).get(success).record(elapsed, TimeUnit.NANOSECONDS);
                if (!success) {
                    if (failureStage == null) failureStage = stage;
                    if (stage == Stage.RELEASE) releaseFailed = true;
                }
            }
        }
    }
}
