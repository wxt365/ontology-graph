package org.ontograph.observability;

import java.sql.SQLException;
import java.time.Duration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.observability.MetadataMetrics.Operation.PUBLISH;
import static org.ontograph.observability.MetadataMetrics.Stage.*;

class MetadataMetricsTest {
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(MetadataMetrics.class);

    MetadataMetricsTest() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void close() {
        logger.detachAppender(appender);
        appender.stop();
        registry.close();
    }

    @Test
    void scope_slowThreshold_logsAtBoundaryAndDuplicateCloseDoesNotDecrementAgain() {
        var scope = new MetadataMetrics(registry, 50).start(PUBLISH);
        var phase = scope.phase(EXECUTE);
        clock.add(Duration.ofMillis(50));
        phase.success();
        phase.close();
        phase.close();
        scope.success();
        scope.close();
        scope.close();
        assertEquals(0, registry.get("ontograph.metadata.active").tag("operation", "publish").gauge().value());
        assertEquals(0, registry.get("ontograph.metadata.stage.active")
                .tags("operation", "publish", "stage", "execute").gauge().value());
        assertEquals(1, registry.get("ontograph.metadata.duration")
                .tags("operation", "publish", "outcome", "success").timer().count());
        assertEquals(1, appender.list.size());
        assertTrue(appender.list.getFirst().getFormattedMessage().contains("outcome=success elapsedMs=50"));
    }

    @Test
    void scope_logPreservesOwnStageDurationsAndUniqueId_withoutMetricCardinalityGrowth() {
        var metrics = new MetadataMetrics(registry, 1);
        for (int operation = 0; operation < 2; operation++) {
            try (var scope = metrics.start(PUBLISH)) {
                for (var stage : new MetadataMetrics.Stage[] {ADMISSION, ACQUIRE, EXECUTE, RELEASE}) {
                    try (var phase = scope.phase(stage)) {
                        clock.add(Duration.ofMillis(stage.ordinal() + 1));
                        phase.success();
                    }
                }
                scope.success();
            }
        }
        assertEquals(2, appender.list.size());
        var ids = new java.util.HashSet<String>();
        for (var event : appender.list) {
            String log = event.getFormattedMessage();
            assertTrue(log.contains("stageMs={admission=1, acquire=2, execute=3, release=4}"), log);
            assertTrue(log.contains("wallElapsedMs=10 clockGapMs=0"), log);
            var match = java.util.regex.Pattern.compile("operationId=([a-f0-9-]{36})").matcher(log);
            assertTrue(match.find());
            assertTrue(ids.add(match.group(1)));
            assertNull(event.getThrowableProxy());
        }
        assertTrue(registry.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                .noneMatch(tag -> tag.getKey().equals("operationId")));
    }

    @Test
    void scope_wallClockDifferenceIsRecorded_withoutChangingMonotonicDuration() {
        var independent = new io.micrometer.core.instrument.Clock() {
            long wall = 1000;
            public long wallTime() { return wall; }
            public long monotonicTime() { return 1; }
        };
        var meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, independent);
        try {
            try (var scope = new MetadataMetrics(meters, 0).start(PUBLISH)) {
                independent.wall += 100;
                scope.failed(new SQLException("不应暴露", "HY000"), false);
            }
            String log = appender.list.getLast().getFormattedMessage();
            assertTrue(log.contains("elapsedMs=0"), log);
            assertTrue(log.contains("wallElapsedMs=100 clockGapMs=100 stageMs={}"), log);
            assertEquals(0, meters.get("ontograph.metadata.duration")
                    .tags("operation", "publish", "outcome", "doris_error").timer().totalTime(java.util.concurrent.TimeUnit.NANOSECONDS));
        } finally {
            meters.close();
        }
    }

    @Test
    void scope_disabledSlowThreshold_doesNotLogSuccessfulLongOperation() {
        try (var scope = new MetadataMetrics(registry, 0).start(PUBLISH)) {
            clock.add(Duration.ofHours(1));
            scope.success();
        }
        assertTrue(appender.list.isEmpty());
    }

    @Test
    void scope_invalidSqlState_doesNotLogArbitraryDriverText() {
        try (var scope = new MetadataMetrics(registry, 0).start(PUBLISH)) {
            scope.failed(new SQLException("敏感SQL", "密钥\n注入", 42), false);
        }
        assertEquals(1, appender.list.size());
        var event = appender.list.getFirst();
        assertTrue(event.getFormattedMessage().contains("sqlState=none vendorCode=42"));
        assertFalse(event.getFormattedMessage().contains("敏感"));
        assertFalse(event.getFormattedMessage().contains("密钥"));
        assertNull(event.getThrowableProxy());
    }

    @Test
    void scope_prometheusExportsActiveStageAndCompletedTimer() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var metrics = new MetadataMetrics(prometheus, 0);
            try (var scope = metrics.start(PUBLISH)) {
                try (var phase = scope.phase(EXECUTE)) {
                    assertEquals(1, sample(prometheus.scrape(), "ontograph_metadata_stage_active",
                            "operation=\"publish\"", "stage=\"execute\""));
                    phase.success();
                }
                scope.success();
            }
            var scrape = prometheus.scrape();
            assertEquals(0, sample(scrape, "ontograph_metadata_active", "operation=\"publish\""));
            assertEquals(1, sample(scrape, "ontograph_metadata_duration_seconds_count",
                    "operation=\"publish\"", "outcome=\"success\""));
            assertEquals(1, sample(scrape, "ontograph_metadata_stage_duration_seconds_count",
                    "operation=\"publish\"", "stage=\"execute\"", "outcome=\"success\""));
        } finally {
            prometheus.close();
        }
    }

    private double sample(String scrape, String name, String... labels) {
        var line = scrape.lines().filter(value -> value.startsWith(name + "{"))
                .filter(value -> java.util.Arrays.stream(labels).allMatch(value::contains))
                .findFirst().orElseThrow(() -> new AssertionError("缺少Prometheus样本：" + name));
        return Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
    }
}
