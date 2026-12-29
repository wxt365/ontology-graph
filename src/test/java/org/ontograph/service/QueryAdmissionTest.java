package org.ontograph.service;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.Schema;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.observability.QueryObservation;
import org.ontograph.quality.DataQuality;
import org.ontograph.workbench.QueryAssets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 在真实编译入口的参数检查处控制时序，不模拟编译器、不连接Doris。
 */
class QueryAdmissionTest {
    private static final String CYPHER = "MATCH (p:person {name:$name}) RETURN p.name";
    @TempDir
    Path state;
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final DataSource pool = mock(DataSource.class);
    private final QueryMetrics metrics = new QueryMetrics(registry, 0);

    @AfterEach
    void close() {
        registry.close();
    }

    private GraphService service() throws Exception {
        return GraphServiceFixture.create(new ObjectMapper(), state, pool, 1, metrics);
    }

    private GraphService.PublishedSchema published() throws Exception {
        return new GraphService.PublishedSchema(1, Schema.load(Path.of("examples/modern/schema.json")));
    }

    private QueryAssets.Content asset(String cypher) {
        return new QueryAssets.Content("人员", "编译准入", cypher,
                Map.of("name", new QueryAssets.Parameter(QueryAssets.Type.STRING, true, null)));
    }

    private void noActiveScope() {
        assertEquals(0, registry.get("ontograph.query.inflight").gauge().value());
        assertTrue(metrics.activeQueries().queries().isEmpty());
        for (var gauge : registry.get("ontograph.query.stage.active").gauges())
            assertEquals(0, gauge.value());
    }

    private static class Arguments extends AbstractMap<String, Object> {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger checks = new AtomicInteger();
        final boolean blocked;

        Arguments(boolean blocked) {
            this.blocked = blocked;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return Map.<String, Object>of("name", "marko").entrySet();
        }

        @Override
        public void forEach(BiConsumer<? super String, ? super Object> action) {
            checks.incrementAndGet();
            entered.countDown();
            if (blocked) try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("编译夹具未及时释放");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
            super.forEach(action);
        }
    }

    @Test
    void query_compilingOccupiesSharedCapacity_rejectsBeforeOtherCompilationOrPool() throws Exception {
        var service = service();
        var published = published();
        var first = new Arguments(true);
        var rejected = new Arguments(false);
        var jobs = mock(org.ontograph.analysis.AnalysisJobs.class, withSettings().mockMaker("mock-maker-inline"));
        service.analysisProcedures(new org.ontograph.analysis.AnalysisProcedures(jobs, new ObjectMapper()));
        when(pool.getConnection()).thenThrow(new SQLException("测试借连接失败"));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> service.query(published, CYPHER, first));
            try {
                assertTrue(first.entered.await(2, TimeUnit.SECONDS));
                assertEquals(1, registry.get("ontograph.query.stage.active").tag("stage", "compile").gauge().value());
                assertThrows(Query.Busy.class, () -> service.query(published, "CREATE (n)", rejected));
                assertThrows(Query.Busy.class, () -> service.query(published, "CALL algo.reachability(", rejected));
                assertThrows(Query.Busy.class, () -> service.query(published, "CALL algo.wccStatusExtra(", rejected));
                // 在线编译额度用尽时，管理过程仍可独立校验和执行。
                String status = "  cAlL algo . WccStatus ($options)";
                assertThrows(IllegalArgumentException.class, () -> service.query(published, status, Map.of()));
                var options = Map.of("ownerNode", "local", "jobId", "test-id");
                when(jobs.status(published.graph(), "local", "test-id", "operator"))
                        .thenThrow(new java.io.IOException("模拟存储失败"));
                assertThrows(SQLException.class, () -> service.query(published, status, Map.of("options", options),
                        new org.ontograph.executor.QueryCancellation(), "operator"));
                verify(jobs).status(published.graph(), "local", "test-id", "operator");
                assertThrows(Query.Busy.class, () -> service.validateAsset(published, asset(CYPHER), rejected));
                assertThrows(Query.Busy.class, () -> service.checkQuality(published,
                        new DataQuality.Options(null, null, null, 5000, 1, 128)));
                assertThrows(Query.Busy.class, () -> service.catalogTables("internal", "graph_demo", "", 1, null));
                var candidate = new org.ontograph.workbench.WorkbenchDocuments.Draft(0L, published.schema(),
                        new org.ontograph.workbench.WorkbenchDocuments.Editor(Map.of(), Map.of()));
                assertThrows(Query.Busy.class, () -> service.reviewModel(candidate, published, java.util.List.of(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
                assertEquals(0, rejected.checks.get());
                verifyNoInteractions(pool);
            } finally {
                first.release.countDown();
            }
            assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
                    () -> pending.get(3, TimeUnit.SECONDS)).getCause());
        }
        assertThrows(SQLException.class, () -> service.query(published, CYPHER, Map.of("name", "marko")));
        verify(pool, times(2)).getConnection();
        noActiveScope();
    }

    @Test
    void asset_compilingOccupiesSameCapacity_cancelledCompileNeverBorrowsConnection() throws Exception {
        var service = service();
        var published = published();
        var first = new Arguments(true);
        var rejected = new Arguments(false);
        var cancellation = new QueryCancellation();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> service.validateAsset(published, asset(CYPHER), first, cancellation));
            try {
                assertTrue(first.entered.await(2, TimeUnit.SECONDS));
                assertThrows(Query.Busy.class, () -> service.query(published, CYPHER, rejected));
                assertThrows(Query.Busy.class, () -> service.validateAsset(published, asset("CREATE (n)"), rejected));
                assertEquals(0, rejected.checks.get());
                cancellation.cancel();
            } finally {
                first.release.countDown();
            }
            assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class,
                    () -> pending.get(3, TimeUnit.SECONDS)).getCause());
        }
        verifyNoInteractions(pool);
        assertThrows(IllegalArgumentException.class, () -> service.query(published, "CREATE (n)", Map.of()));
        noActiveScope();
    }

    @Test
    void query_cancelledWhileCompiling_releasesPermitAndKeepsCompileObservation() throws Exception {
        var service = service();
        var published = published();
        var first = new Arguments(true);
        var cancellation = new QueryCancellation();
        cancellation.enableDiagnostics();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> service.query(published, CYPHER, first, cancellation));
            try {
                assertTrue(first.entered.await(2, TimeUnit.SECONDS));
                cancellation.cancel();
            } finally {
                first.release.countDown();
            }
            assertInstanceOf(QueryCancellation.Cancelled.class, assertThrows(ExecutionException.class,
                    () -> pending.get(3, TimeUnit.SECONDS)).getCause());
        }
        verifyNoInteractions(pool);
        assertSame(QueryObservation.NONE, cancellation.observation());
        assertEquals(0, cancellation.summary().sqlAttempts());
        assertEquals(1, registry.get("ontograph.query.duration").tag("outcome", "cancelled").timer().count());
        assertThrows(IllegalArgumentException.class, () -> service.query(published, "CREATE (n)", Map.of()));
        noActiveScope();
    }

    @Test
    void invalidTextOrPreCancellation_rejectsBeforeCompilerAndDoesNotConsumePermit() throws Exception {
        var service = service();
        var published = published();
        var arguments = new Arguments(false);
        for (String text : new String[]{null, "", " ", "x".repeat(65537)}) {
            assertThrows(IllegalArgumentException.class, () -> service.query(published, text, arguments));
            assertThrows(IllegalArgumentException.class, () -> service.validateAsset(published, asset(text), arguments));
        }
        var cancellation = new QueryCancellation();
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class,
                () -> service.validateAsset(published, asset(CYPHER), arguments, cancellation));
        assertEquals(0, arguments.checks.get());
        verifyNoInteractions(pool);
        assertThrows(IllegalArgumentException.class, () -> service.query(published, "CREATE (n)", Map.of()));
        noActiveScope();
    }

    @Test
    void compileFailureOrError_releasesPermitWithoutLeakingObservation() throws Exception {
        var service = service();
        var published = published();
        var fatal = new Arguments(false) {
            @Override
            public void forEach(BiConsumer<? super String, ? super Object> action) {
                throw new AssertionError("可控编译中断");
            }
        };
        assertThrows(AssertionError.class, () -> service.query(published, CYPHER, fatal));
        assertThrows(AssertionError.class, () -> service.validateAsset(published, asset(CYPHER), fatal));
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalArgumentException.class, () -> service.query(published, "CREATE (n)", Map.of()));
            assertThrows(IllegalArgumentException.class, () -> service.validateAsset(published, asset("CREATE (n)"), Map.of()));
        }
        verifyNoInteractions(pool);
        noActiveScope();
        when(pool.getConnection()).thenThrow(new SQLException("测试池失败"));
        assertThrows(SQLException.class, () -> service.query(published, CYPHER, Map.of("name", "marko")));
        verify(pool).getConnection();
        noActiveScope();
    }
}
