package org.ontograph.service;

import java.nio.file.Path;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.sql.DataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.planner.Compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实编译和结果组装，仅JDBC数据源为替身；不连接Doris。 */
class QueryResultLimitsTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(QueryResultLimits.class)
    static class Properties {}

    @Test void configuration_bindsDefaultAndOverride_withoutChangingGlobalConstant() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(100_000, context.getBean(QueryResultLimits.class).maxResultRows());
            assertEquals(512 * 1024, context.getBean(QueryResultLimits.class).maxRowBytes().toBytes());
            assertEquals(8 * 1024 * 1024, context.getBean(QueryResultLimits.class).maxResultBytes().toBytes());
            assertEquals(30, context.getBean(QueryResultLimits.class).timeoutSeconds());
            assertEquals(1000, context.getBean(QueryResultLimits.class).maxListValues());
        });
        runner.withPropertyValues("graph.query.max-result-rows=200000").run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(200_001, context.getBean(QueryResultLimits.class).probeRows());
            assertEquals(100_000, Compiler.MAX_ROWS);
        });
    }

    @Test void configuration_listBudget_bindsOverrideAndRejectsInvalidValues() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.withPropertyValues("graph.query.max-list-values=2000").run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(2000, context.getBean(QueryResultLimits.class).maxListValues());
        });
        for (String value : new String[] { "0", "-1", "4097", "1.5", "2147483648", "invalid" }) {
            runner.withPropertyValues("graph.query.max-list-values=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
        }
    }

    @Test void configuration_frontierFinalBudgets_bindAndRejectInvalidValues() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.run(context -> {
            var limits = context.getBean(QueryResultLimits.class).executionLimits();
            assertEquals(32768, limits.maxFinalParameters());
            assertEquals(131072, limits.maxFinalCells());
        });
        runner.withPropertyValues("graph.query.max-final-parameters=65536", "graph.query.max-final-cells=262144")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var limits = context.getBean(QueryResultLimits.class).executionLimits();
                    assertEquals(65536, limits.maxFinalParameters());
                    assertEquals(262144, limits.maxFinalCells());
                });
        for (String value : new String[] { "0", "-1", "1.5", "2147483647", "2147483648", "invalid" })
            runner.withPropertyValues("graph.query.max-final-parameters=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
        for (String value : new String[] { "0", "-1", "1.5", "9223372036854775807", "9223372036854775808" })
            runner.withPropertyValues("graph.query.max-final-cells=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
    }

    @Test void configuration_dataSizesAndTimeout_bindUnitsAndRejectInvalidRelationships() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Properties.class);
        runner.withPropertyValues("graph.query.max-row-bytes=1MB", "graph.query.max-result-bytes=16MB",
                "graph.query.timeout-seconds=45").run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(new Query.ExecutionLimits(45, 1024 * 1024, 16 * 1024 * 1024),
                            context.getBean(QueryResultLimits.class).executionLimits());
                });
        for (String[] values : new String[][] {
                { "graph.query.max-row-bytes=0B" }, { "graph.query.max-result-bytes=-1MB" },
                { "graph.query.max-row-bytes=9MB", "graph.query.max-result-bytes=8MB" },
                { "graph.query.max-result-bytes=invalid" }, { "graph.query.max-result-bytes=9999999999999999TB" },
                { "graph.query.max-row-bytez=1MB" },
                { "graph.query.timeout-seconds=0" }, { "graph.query.timeout-seconds=-1" },
                { "graph.query.timeout-seconds=1.5" }, { "graph.query.timeout-seconds=2147483648" } }) {
            runner.withPropertyValues(values).run(context -> assertNotNull(context.getStartupFailure()));
        }
    }

    @Test void query_configuredByteBudgetsAndTimeout_areIsolatedBetweenInstances() throws Exception {
        try (var narrow = new Fixture(1, "a".repeat(200), limits(3, 128, 256, 7));
             var wide = new Fixture(1, "a".repeat(200), limits(3, 512, 1024, 37))) {
            var error = assertThrows(Query.ResultLimit.class, () -> narrow.query(""));
            assertEquals("ROW_BYTES", error.limit().constraint());
            assertEquals(128, error.limit().maximum());
            assertTrue(error.limit().observed() > 128);
            assertTrue(error.getMessage().contains("限制=128字节"));
            assertEquals(1, wide.query("").rows().size());
            verify(wide.statement).setQueryTimeout(37);
            assertThrows(Query.ResultLimit.class, () -> narrow.query(""));
            assertEquals(512 * 1024, Query.MAX_ROW_BYTES);
        }
        try (var small = new Fixture(3, "abc", limits(3, 8, 16, 30))) {
            var error = assertThrows(Query.ResultLimit.class, () -> small.query(""));
            assertEquals("RESULT_BYTES", error.limit().constraint());
            assertEquals(16, error.limit().maximum());
            assertEquals(24, error.limit().observed());
            assertEquals(1, small.slots.availablePermits());
        }
    }

    @Test void query_raisingConfiguredRowBudget_readsFieldsAboveTheFormerStaticLimit() throws Exception {
        try (var wide = new Fixture(1, "a".repeat(600_000), limits(3, 1024 * 1024, 2 * 1024 * 1024, 30))) {
            assertEquals(600_000, ((String) wide.query("").rows().getFirst().getFirst()).length());
        }
    }

    @Test void configuration_invalidOrOverflowingValues_failAtStartup() {
        for (String value : new String[] { "0", "-1", "2147483647", "2147483648", "1.5", "invalid" }) {
            new ApplicationContextRunner().withUserConfiguration(Properties.class)
                    .withPropertyValues("graph.query.max-result-rows=" + value)
                    .run(context -> assertNotNull(context.getStartupFailure(), value));
        }
        assertEquals(Integer.MAX_VALUE, limits(Integer.MAX_VALUE - 1, 512 * 1024, 8 * 1024 * 1024, 30).probeRows());
    }

    @Test void query_defaultAllowsOneHundredThousandRows_andDetectsOnlyOverflow() throws Exception {
        try (var exact = new Fixture(100_000, "person", QueryResultLimits.DEFAULT)) {
            var page = exact.query("");
            assertEquals(100_000, page.rows().size());
            assertFalse(page.truncated());
            assertTrue(exact.sql.endsWith("LIMIT 100001"));
            verify(exact.statement).setQueryTimeout(Query.DEFAULT_TIMEOUT_SECONDS);
        }
        try (var overflow = new Fixture(100_001, "person", QueryResultLimits.DEFAULT)) {
            var page = overflow.query("");
            assertEquals(100_000, page.rows().size());
            assertTrue(page.truncated());
            assertEquals(1, overflow.slots.availablePermits());
            verify(overflow.connection).close();
        }
    }

    @Test void query_configuredCapAndSmallerExplicitLimit_controlSqlAndTruncation() throws Exception {
        try (var limited = new Fixture(10, "person", limits(3, 512 * 1024, 8 * 1024 * 1024, 30))) {
            assertTrue(limited.query("").truncated());
            assertTrue(limited.sql.endsWith("LIMIT 4"));
            var small = limited.query(" LIMIT 2");
            assertEquals(2, small.rows().size());
            assertFalse(small.truncated());
            assertTrue(limited.sql.endsWith("LIMIT 2"));
            var empty = limited.query(" LIMIT 0");
            assertTrue(empty.rows().isEmpty());
            assertFalse(empty.truncated());
            var large = limited.query(" LIMIT 1000");
            assertEquals(3, large.rows().size());
            assertTrue(large.truncated());
        }
    }

    private static QueryResultLimits limits(int rows, long rowBytes, long resultBytes, int timeout) {
        return new QueryResultLimits(rows, DataSize.ofBytes(rowBytes), DataSize.ofBytes(resultBytes), timeout,
                Compiler.DEFAULT_MAX_LIST_VALUES);
    }

    @Test void query_largerRowCapStillEnforcesByteBudget_andReleasesResources() throws Exception {
        try (var wide = new Fixture(100_001, "x".repeat(128), QueryResultLimits.DEFAULT)) {
            var error = assertThrows(Query.ResultLimit.class, () -> wide.query(""));
            assertEquals("RESULT_BYTES", error.limit().constraint());
            assertEquals(1, wide.slots.availablePermits());
            verify(wide.statement).close();
            verify(wide.connection).close();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        private final Semaphore slots = new Semaphore(1);
        private final Connection connection = mock(Connection.class);
        private final PreparedStatement statement = mock(PreparedStatement.class);
        private final DorisQueryExecution execution;
        private final GraphService.PublishedSchema published;
        private String sql;

        Fixture(int availableRows, String value, QueryResultLimits limits) throws Exception {
            var source = mock(DataSource.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                sql = invocation.getArgument(0);
                var matcher = Pattern.compile(" LIMIT (\\d+)$").matcher(sql);
                assertTrue(matcher.find(), sql);
                int count = Math.min(availableRows, Integer.parseInt(matcher.group(1)));
                var metadata = mock(ResultSetMetaData.class);
                when(metadata.getColumnCount()).thenReturn(1);
                var position = new AtomicInteger();
                // 大行数夹具用轻量代理，避免Mockito为每次next/getObject保留调用记录。
                var rows = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                        new Class<?>[] { ResultSet.class }, (proxy, method, args) -> switch (method.getName()) {
                            case "next" -> position.incrementAndGet() <= count;
                            case "getMetaData" -> metadata;
                            case "getObject" -> value;
                            case "close" -> null;
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
                when(statement.executeQuery()).thenReturn(rows);
                return statement;
            });
            execution = new DorisQueryExecution(source, slots, new QueryMetrics(registry, 0),
                    TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, limits, "test");
            published = new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
        }

        GraphService.Result query(String suffix) throws Exception {
            return execution.query(published, "MATCH (n:person) RETURN n.name" + suffix,
                    Map.of(), new QueryCancellation(), null);
        }

        @Override public void close() {
            registry.close();
        }
    }
}
