package org.ontograph.analysis;

import org.ontograph.GraphFixtures;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.cluster.*;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.storage.MetadataStorage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisJobsTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final ClusterProperties cluster = new ClusterProperties(false, "", Map.of(), 1000, 15000, 3600000, 60000, 60000, 8);

    private AnalysisProperties limits(int queued, long retention) {
        var b = AnalysisProperties.DEFAULT;
        return new AnalysisProperties(root.resolve("jobs").toString(), 1, queued, 8, 100, 100, b.maxWorkBytes(), b.maxResultBytes(),
                b.maxDiskBytes(), b.maxRowBytes(), 10000, 5, retention, 1000, 20);
    }

    private WccProjection projection() { return new WccProjection(1, List.of("P"), List.of("R"), null); }
    private void published() throws Exception {
        var schema = new Schema(Map.of("P", GraphFixtures.mapping("source", "id", null, null, null, null, Map.of())),
                Map.of("R", GraphFixtures.mapping("edges", "id", "P", "P", "id", "id", Map.of())));
        new MappingStore(root.resolve("schemas"), json).publish("example", schema, 0L, MappingVersionsTest.metadata());
    }
    private AnalysisJob.Status waitFor(AnalysisJobs jobs, String id, Set<String> states) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var value = jobs.status("example", "local", id, "user");
            if (states.contains(value.state().name())) return value;
            if (System.nanoTime() > until) fail("作业未结束 " + value);
            Thread.sleep(10);
        }
    }

    @Test
    void queue_cancelIdempotencyScopeDrainAndFailure_releaseDedicatedWorkWithoutResubmitting() throws Exception {
        published();
        var source = mock(DataSource.class);
        var acquired = new CountDownLatch(1); var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            acquired.countDown();
            if (!release.await(4, TimeUnit.SECONDS)) throw new SQLException("受控等待未释放");
            throw new SQLException("受控源端失败，不包含业务SQL");
        });
        var admission = new WorkAdmission(cluster);
        var registry = new SimpleMeterRegistry();
        try (var jobs = new AnalysisJobs(limits(1, 1000), source, json, root.resolve("schemas"), null,
                admission, cluster, new InstanceIdentity(), registry)) {
            String running = UUID.randomUUID().toString(), queued = UUID.randomUUID().toString();
            jobs.submit("example", "local", running, "user", projection());
            assertTrue(acquired.await(2, TimeUnit.SECONDS));
            jobs.submit("example", "local", queued, "user", projection());
            assertEquals(AnalysisJob.State.QUEUED, jobs.status("example", "local", queued, "user").state());
            assertEquals("ANALYSIS_BUSY", assertThrows(AnalysisFailure.class,
                    () -> jobs.submit("example", "local", UUID.randomUUID().toString(), "user", projection())).detail().code());
            assertEquals(AnalysisJob.State.LOADING, jobs.submit("example", "local", running, "user", projection()).state());
            assertThrows(AnalysisFailure.class, () -> jobs.status("example", "local", running, "other"));
            assertThrows(AnalysisFailure.class, () -> jobs.delete("example", "local", running, "user"));
            assertEquals(AnalysisJob.State.CANCELLED, jobs.cancel("example", "local", queued, "user").state());
            admission.drain();
            assertThrows(AnalysisFailure.class, () -> jobs.submit("example", "local", UUID.randomUUID().toString(), "user", projection()));
            assertEquals(AnalysisJob.State.CANCEL_REQUESTED, jobs.cancel("example", "local", running, "user").state());
            release.countDown();
            assertEquals(AnalysisJob.State.CANCELLED, waitFor(jobs, running, Set.of("CANCELLED")).state());
            verify(source, times(1)).getConnection();
            Thread.sleep(1100);
            assertEquals(AnalysisJob.State.EXPIRED, jobs.status("example", "local", running, "user").state());
            jobs.delete("example", "local", running, "user");
            assertEquals("ANALYSIS_DELETED", assertThrows(AnalysisFailure.class,
                    () -> jobs.submit("example", "local", running, "user", projection())).detail().code());
            assertEquals(1, jobs.list("example", "local", "user", null, 20).items().size());
        } finally {release.countDown(); registry.close();}
    }

    @Test
    void failureThenFreshRequest_preservesFailureAndRestartsWithoutQueryReplay() throws Exception {
        published();
        var source = mock(DataSource.class); when(source.getConnection()).thenThrow(new SQLException("受控断链"));
        var registry = new SimpleMeterRegistry();
        var admission = new WorkAdmission(cluster);
        String id = UUID.randomUUID().toString();
        try (var jobs = new AnalysisJobs(limits(1, 60000), source, json, root.resolve("schemas"), null,
                admission, cluster, new InstanceIdentity(), registry)) {
            jobs.submit("example", "local", id, "user", projection());
            var failed = waitFor(jobs, id, Set.of("FAILED"));
            assertEquals("DORIS_ERROR", failed.failure().code());
            assertThrows(AnalysisFailure.class, () -> jobs.page("example", "local", id, "user", null, 100));
            String next = UUID.randomUUID().toString();
            jobs.submit("example", "local", next, "user", projection());
            waitFor(jobs, next, Set.of("FAILED"));
        }
        try (var reopened = new AnalysisJobs(limits(1, 60000), source, json, root.resolve("schemas"), null,
                admission, cluster, new InstanceIdentity(), registry)) {
            assertEquals(AnalysisJob.State.FAILED, reopened.submit("example", "local", id, "user", projection()).state());
            verify(source, times(2)).getConnection();
        } finally {registry.close();}
    }

    @Test
    void retainedJobQuota_requiresExplicitDeleteBeforeAcceptingNewIdentifier() throws Exception {
        published();
        var source = mock(DataSource.class); when(source.getConnection()).thenThrow(new SQLException("受控失败"));
        var b = limits(0, 60000);
        var limits = new AnalysisProperties(b.stateDir(), 1, 0, 1, b.maxVertices(), b.maxEdges(), b.maxWorkBytes(),
                b.maxResultBytes(), b.maxDiskBytes(), b.maxRowBytes(), b.timeoutMs(), b.sqlTimeoutSeconds(), b.retentionMs(), b.shutdownMs(), b.pageRows());
        var registry = new SimpleMeterRegistry();
        try (var jobs = new AnalysisJobs(limits, source, json, root.resolve("schemas"), null,
                new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry)) {
            String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
            jobs.submit("example", "local", first, "user", projection());
            waitFor(jobs, first, Set.of("FAILED"));
            long idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (registry.get("ontograph.analysis.active").gauge().value() != 0 && System.nanoTime() < idleDeadline) Thread.sleep(5);
            assertEquals("JOBS", assertThrows(AnalysisFailure.class,
                    () -> jobs.submit("example", "local", second, "user", projection())).detail().constraint());
            jobs.delete("example", "local", first, "user");
            jobs.submit("example", "local", second, "user", projection());
            waitFor(jobs, second, Set.of("FAILED"));
            assertEquals(1, jobs.list("example", "local", "user", null, 20).items().size());
            assertEquals("ANALYSIS_DELETED", assertThrows(AnalysisFailure.class,
                    () -> jobs.submit("example", "local", first, "user", projection())).detail().code());
        } finally {registry.close();}
    }


    @Test
    void cancellation_connectionCloseFailureIsUnconfirmedRatherThanSuccessfulCancellation() throws Exception {
        published();
        var source = mock(DataSource.class); var db = mock(java.sql.Connection.class);
        var acquired = new CountDownLatch(1); var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            acquired.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            return db;
        });
        doThrow(new SQLException("受控连接归还失败")).when(db).close();
        var registry = new SimpleMeterRegistry();
        try (var jobs = new AnalysisJobs(limits(1, 60000), source, json, root.resolve("schemas"), null,
                new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry)) {
            String id = UUID.randomUUID().toString();
            jobs.submit("example", "local", id, "user", projection());
            assertTrue(acquired.await(2, TimeUnit.SECONDS));
            jobs.cancel("example", "local", id, "user"); release.countDown();
            var value = waitFor(jobs, id, Set.of("FAILED", "CANCELLED"));
            assertEquals(AnalysisJob.State.FAILED, value.state());
            assertEquals("CANCEL_UNCONFIRMED", value.failure().code());
            verify(db, times(1)).close();
        } finally {release.countDown(); registry.close();}
    }


    @Test
    void configuration_canonicalPathCannotPlaceArtifactsInsideMetadataThroughAlias() throws Exception {
        published();
        Path alias = root.resolve("metadata-alias");
        java.nio.file.Files.createSymbolicLink(alias, root.resolve("schemas"));
        var b = limits(0, 60000);
        var limits = new AnalysisProperties(alias.toString(), b.workers(), b.maxQueued(), b.maxJobs(), b.maxVertices(), b.maxEdges(),
                b.maxWorkBytes(), b.maxResultBytes(), b.maxDiskBytes(), b.maxRowBytes(), b.timeoutMs(), b.sqlTimeoutSeconds(), b.retentionMs(), b.shutdownMs(), b.pageRows());
        var registry = new SimpleMeterRegistry();
        try {
            assertThrows(IllegalArgumentException.class, () -> new AnalysisJobs(limits, mock(DataSource.class), json,
                    root.resolve("schemas"), null, new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry));
            assertFalse(java.nio.file.Files.exists(root.resolve("schemas/local")));
        } finally {registry.close();}
    }


    @Test
    void cancel_queueCleanupFailure_releasesSlotAndRecoversAfterStorageRepair() throws Exception {
        published();
        var source = mock(DataSource.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            throw new SQLException("受控结束");
        });
        var registry = new SimpleMeterRegistry();
        try (var jobs = new AnalysisJobs(limits(1, 60000), source, json, root.resolve("schemas"), null,
                     new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry)) {
            String running = UUID.randomUUID().toString();
            String queued = UUID.randomUUID().toString();
            jobs.submit("example", "local", running, "user", projection());
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                jobs.submit("example", "local", queued, "user", projection());
                var unexpected = Files.createFile(root.resolve("jobs/local").resolve(queued).resolve("unexpected"));
                assertThrows(IOException.class, () -> jobs.cancel("example", "local", queued, "user"));
                assertFalse(jobs.healthy());
                assertEquals(1, registry.get("ontograph.analysis.active").gauge().value());
                assertEquals(0, registry.get("ontograph.analysis.queued").gauge().value());
                Files.move(unexpected, root.resolve("recovered"));
            } finally {
                release.countDown();
            }
            waitFor(jobs, running, Set.of("FAILED"));
            waitFor(jobs, queued, Set.of("INTERRUPTED"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!jobs.healthy() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(jobs.healthy());
            assertEquals(0, registry.get("ontograph.analysis.active").gauge().value());
            String next = UUID.randomUUID().toString();
            jobs.submit("example", "local", next, "user", projection());
            waitFor(jobs, next, Set.of("FAILED"));
            verify(source, times(2)).getConnection();
        } finally {
            registry.close();
        }
    }

    @Test
    void cancel_terminalWriteFailure_hasNoPhantomWorkerAndKeepsDurableIntent() throws Exception {
        published();
        var source = mock(DataSource.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new SQLException("受控失败");
        });
        var limits = limits(1, 60000);
        var registry = new SimpleMeterRegistry();
        String running = UUID.randomUUID().toString();
        String queued = UUID.randomUUID().toString();
        // 仅拒绝离队后的终态替换。其余操作委托真实目录，验证已落盘的取消意向可恢复。
        try (var disk = new AnalysisStore(root.resolve("jobs/local"), json, limits);
             var jobs = new AnalysisJobs(limits, source, json, root.resolve("schemas"), null,
                     new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry, (root, mapper, settings) -> {
                         var store = delegate(disk);
                         doThrow(new IOException("终态写入失败")).when(store).save(argThat(
                                 value -> value.id().equals(queued) && value.state() == AnalysisJob.State.CANCELLED));
                         return store;
                     })) {
            try {
                jobs.submit("example", "local", running, "user", projection());
                assertTrue(started.await(2, TimeUnit.SECONDS));
                jobs.submit("example", "local", queued, "user", projection());
                assertThrows(IOException.class, () -> jobs.cancel("example", "local", queued, "user"));
                assertFalse(jobs.healthy());
                assertEquals(1, registry.get("ontograph.analysis.active").gauge().value());
                assertEquals(AnalysisJob.State.CANCEL_REQUESTED, disk.find(queued).state());
            } finally {
                release.countDown();
            }
            waitFor(jobs, queued, Set.of("INTERRUPTED"));
            verify(source, times(1)).getConnection();
        } finally {
            registry.close();
        }
    }

    @Test
    void cancel_dequeuedTaskOwnsItsCleanupUntilConnectionReturns() throws Exception {
        published();
        var source = mock(DataSource.class);
        var first = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            first.countDown();
            releaseFirst.await(10, TimeUnit.SECONDS);
            throw new SQLException("运行作业受控失败");
        }).thenAnswer(call -> {
            second.countDown();
            releaseSecond.await(10, TimeUnit.SECONDS);
            throw new SQLException("离队作业受控失败");
        });
        var registry = new SimpleMeterRegistry();
        try (var jobs = new AnalysisJobs(limits(1, 60000), source, json, root.resolve("schemas"), null,
                new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry)) {
            String queued = UUID.randomUUID().toString();
            try {
                jobs.submit("example", "local", UUID.randomUUID().toString(), "user", projection());
                assertTrue(first.await(2, TimeUnit.SECONDS));
                jobs.submit("example", "local", queued, "user", projection());
                releaseFirst.countDown();
                assertTrue(second.await(2, TimeUnit.SECONDS));
                assertEquals(AnalysisJob.State.CANCEL_REQUESTED, jobs.cancel("example", "local", queued, "user").state());
                assertEquals(1, registry.get("ontograph.analysis.active").gauge().value());
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
            waitFor(jobs, queued, Set.of("CANCELLED"));
            verify(source, times(2)).getConnection();
        } finally {
            registry.close();
        }
    }

    private AnalysisStore delegate(AnalysisStore disk) {
        return mock(AnalysisStore.class, withSettings().mockMaker("mock-maker-inline")
                .defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(disk)));
    }

    @Test
    void submit_failureAfterPublication_preservesOriginalIdWithoutRunningAgain() throws Exception {
        published();
        var source = mock(DataSource.class);
        var limits = limits(1, 60000);
        var registry = new SimpleMeterRegistry();
        String id = UUID.randomUUID().toString();
        Path directory = root.resolve("jobs/local");
        try (var disk = new AnalysisStore(directory, json, limits);
             var jobs = new AnalysisJobs(limits, source, json, root.resolve("schemas"), null,
                     new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry, (root, mapper, settings) -> {
                         var store = delegate(disk);
                         doAnswer(call -> {
                             // 模拟记录已经可见，但持久化调用未能确认成功。
                             disk.save(call.getArgument(0));
                             throw new IOException("提交结果未知");
                         }).when(store).save(argThat(value -> value.state() == AnalysisJob.State.QUEUED));
                         return store;
                     })) {
            assertThrows(IOException.class, () -> jobs.submit("example", "local", id, "user", projection()));
            assertEquals(id, jobs.submit("example", "local", id, "user", projection()).id());
            assertEquals(List.of(id), disk.ids());
            assertEquals(0, registry.get("ontograph.analysis.active").gauge().value());
            verifyNoInteractions(source);
        } finally {
            registry.close();
        }
        try (var disk = new AnalysisStore(directory, json, limits)) {
            assertEquals(AnalysisJob.State.INTERRUPTED, disk.find(id).state());
        }
    }

    @Test
    void list_expiredSnapshotCannotRecreateConcurrentlyDeletedRecord() throws Exception {
        published();
        var limits = limits(1, 60000);
        var registry = new SimpleMeterRegistry();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String id = UUID.randomUUID().toString();
        var schema = new MappingStore(root.resolve("schemas"), json).current("example").schema();
        String past = java.time.Instant.now().minusSeconds(5).toString();
        var cancelled = new AnalysisJob.Record(1, id, "example", "local", UUID.randomUUID().toString(),
                "user", projection(), schema, past, past, past, AnalysisJob.State.CANCELLED,
                AnalysisJob.Progress.EMPTY, null, null);
        try (var disk = new AnalysisStore(root.resolve("jobs/local"), json, limits);
             var jobs = new AnalysisJobs(limits, mock(DataSource.class), json, root.resolve("schemas"), null,
                     new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry, (root, mapper, settings) -> {
                         disk.save(cancelled);
                         var store = delegate(disk);
                         doAnswer(call -> {
                             var snapshot = disk.find(id);
                             if (Thread.currentThread().isVirtual() && started.getCount() > 0) {
                                 started.countDown();
                                 release.await(5, TimeUnit.SECONDS);
                             }
                             return snapshot;
                         }).when(store).find(id);
                         return store;
                     });
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var listing = workers.submit(() -> jobs.list("example", "local", "user", null, 10));
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                var deletion = workers.submit(() -> {
                    jobs.delete("example", "local", id, "user");
                    return null;
                });
                deletion.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertTrue(listing.get(2, TimeUnit.SECONDS).items().isEmpty());
            assertNull(disk.find(id));
            assertTrue(disk.deleted(id, "example", "user"));
        } finally {
            registry.close();
        }
    }

    @Test
    void page_blockedReadLocksOnlyItsOwnResultAndReleasesAfterFailure() throws Exception {
        published();
        var limits = limits(1, 60000);
        var registry = new SimpleMeterRegistry();
        var source = mock(DataSource.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String id = UUID.randomUUID().toString();
        var schema = new MappingStore(root.resolve("schemas"), json).current("example").schema();
        String now = java.time.Instant.now().toString();
        var result = new AnalysisJob.ResultInfo(0, 0, 0, 20, List.of(), "v1:" + "a".repeat(64),
                "b".repeat(64), AnalysisJob.CONSISTENCY);
        var success = new AnalysisJob.Record(1, id, "example", "local", UUID.randomUUID().toString(),
                "user", projection(), schema, now, now, null, AnalysisJob.State.SUCCEEDED,
                AnalysisJob.Progress.EMPTY, null, result);
        try (var disk = new AnalysisStore(root.resolve("jobs/local"), json, limits);
             var jobs = new AnalysisJobs(limits, source, json, root.resolve("schemas"), null,
                     new WorkAdmission(cluster), cluster, new InstanceIdentity(), registry, (root, mapper, settings) -> {
                         disk.save(success);
                         var store = delegate(disk);
                         doAnswer(call -> {
                             started.countDown();
                             release.await(5, TimeUnit.SECONDS);
                             throw new IOException("模拟慢页读取失败");
                         }).when(store).page(any(), isNull(), eq(1));
                         return store;
                     });
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = workers.submit(() -> jobs.page("example", "local", id, "user", null, 1));
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                var status = workers.submit(() -> jobs.status("example", "local", id, "user"));
                assertEquals(AnalysisJob.State.SUCCEEDED, status.get(2, TimeUnit.SECONDS).state());
                var failure = assertThrows(AnalysisFailure.class, () -> jobs.delete("example", "local", id, "user"));
                assertEquals("ANALYSIS_READING", failure.detail().code());
            } finally {
                release.countDown();
            }
            assertInstanceOf(IOException.class, assertThrows(ExecutionException.class, read::get).getCause());
            jobs.delete("example", "local", id, "user");
            assertTrue(disk.deleted(id, "example", "user"));
        } finally {
            registry.close();
        }
    }
}
