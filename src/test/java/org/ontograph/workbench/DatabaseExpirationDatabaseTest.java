package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.metadata.storage.MetadataTestSupport;
import org.ontograph.metadata.storage.ExpirationRecovery;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/**
 * 独占可丢弃元数据库；故障只注入本测试连接，不影响其他应用或Doris。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class DatabaseExpirationDatabaseTest {
    @TempDir
    Path root;
    MetadataTestSupport support;
    DatabaseExpirationTest.Fixture fixture;
    private static final String TOKEN = MetadataMigrationTest.TOKEN;

    @BeforeEach
    void open() throws Exception {
        support = new MetadataTestSupport();
        clear();
        fixture = DatabaseExpirationTest.fixture(root);
        support.database.freeze(TOKEN);
        MetadataReaderFloorDatabaseTest.seedVersionTwo(support, fixture);
    }

    @AfterEach
    void close() throws Exception {
        try {
            clear();
        } finally {
            support.close();
        }
    }

    private void clear() throws SQLException {
        try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM og_metadata_document");
            statement.executeUpdate("DELETE FROM og_metadata_graph");
            statement.executeUpdate("UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1");
        }
    }

    private MetadataSnapshots.ExpirationResult apply(MetadataDatabase database) throws IOException {
        return MetadataSnapshots.expireDatabase(database, fixture.source(), fixture.planFile(), TOKEN,
                fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY));
    }

    private ExpirationRecovery.Assessment review(MetadataDatabase database) throws IOException {
        return MetadataSnapshots.reviewDatabaseExpiration(database, fixture.source(), fixture.planFile(), TOKEN,
                fixture.digest()).assessment();
    }

    private WorkbenchStore store(MetadataDatabase database) throws IOException {
        return new WorkbenchStore(root.resolve("unused"), new ObjectMapper(), database);
    }

    private void assertExpired(MetadataDatabase database) throws Exception {
        var store = store(database);
        assertEquals(4, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
        assertEquals(1, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 1).revision());
        for (int revision : new int[]{2, 3}) {
            assertThrows(QueryAssets.RevisionExpired.class,
                    () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), revision));
        }
        assertEquals(1, store.board("foreign", "default").content().cards().getFirst().queryRevision());
        assertTrue(database.maintenanceStatus().frozen());
    }

    @Test
    void apply_commitsExactBuiltResult_andRetryReadsAcrossNewPool() throws Exception {
        var before = DatabaseExpirationTest.files(root);
        var original = support.database.snapshot(TOKEN);
        assertEquals(ExpirationRecovery.State.ORIGINAL, review(support.database).state());
        DatabaseExpirationTest.assertBytes(original, support.database.snapshot(TOKEN));
        var first = apply(support.database);
        assertFalse(first.reused());
        assertEquals(MetadataSnapshots.inspect(fixture.result()), first.snapshot());
        try (var second = new MetadataTestSupport()) {
            assertExpired(second.database);
            var complete = second.database.snapshot(TOKEN);
            var inspected = review(second.database);
            assertEquals(ExpirationRecovery.State.COMPLETED, inspected.state());
            assertEquals(first.snapshot().digest(), inspected.observedDigest());
            DatabaseExpirationTest.assertBytes(complete, second.database.snapshot(TOKEN));
            var retried = apply(second.database);
            assertTrue(retried.reused());
            assertEquals(first.snapshot(), retried.snapshot());
            MetadataSnapshots.exportDatabase(second.database, root.resolve("returned"), TOKEN);
            assertEquals(first.snapshot(), MetadataSnapshots.inspect(root.resolve("returned")));
        }
        // 只比较原文件，返回包单独核验；维护应用不能改写源状态、计划或源包。
        for (var entry : before.entrySet()) {
            assertArrayEquals(entry.getValue(), java.nio.file.Files.readAllBytes(root.resolve(entry.getKey())));
        }
        assertFalse(java.nio.file.Files.exists(root.resolve("unused")));
    }

    @Test
    void apply_requiresSameTokenFrozenTarget_andRejectsNoConfirmation() throws Exception {
        var before = support.database.snapshot(TOKEN);
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.expireDatabase(support.database,
                fixture.source(), fixture.planFile(), UUID.randomUUID().toString(), fixture.digest(),
                Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        assertThrows(IOException.class, () -> MetadataSnapshots.expireDatabase(support.database,
                fixture.source(), fixture.planFile(), TOKEN, fixture.digest(), Set.of()));
        support.database.thaw(TOKEN);
        assertThrows(IllegalStateException.class, () -> apply(support.database));
        support.database.freeze(TOKEN);
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
    }

    @Test
    void apply_newQueryHeadRejectsOldPlan_withoutOverwritingNewRevision() throws Exception {
        support.database.thaw(TOKEN);
        var store = store(support.database);
        var head = store.query(MetadataMigrationTest.GRAPH, fixture.query());
        store.query(MetadataMigrationTest.GRAPH, fixture.query(), 4, head.content(), head.validation());
        support.database.freeze(TOKEN);
        var before = support.database.snapshot(TOKEN);
        assertThrows(IOException.class, () -> apply(support.database));
        assertEquals(ExpirationRecovery.State.CONFLICT, review(support.database).state());
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
        assertEquals(5, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
        assertEquals(2, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 2).revision());
    }

    @Test
    void apply_newCrossGraphPinRejectsOldPlan_andPreservesReferencedRevision() throws Exception {
        support.database.thaw(TOKEN);
        var card = new WorkbenchDocuments.Card("later-pin", "新增固定引用", MetadataMigrationTest.GRAPH,
                null, "{}", "table", 12, 320, fixture.query(), 2L, null, null);
        store(support.database).board("another", "default", 0,
                new WorkbenchDocuments.Dashboard("另一个图", java.util.List.of(card)));
        support.database.freeze(TOKEN);
        var before = support.database.snapshot(TOKEN);
        assertThrows(IOException.class, () -> apply(support.database));
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
        assertEquals(2, store(support.database).query(MetadataMigrationTest.GRAPH, fixture.query(), 2).revision());
    }

    @FunctionalInterface
    interface UpdateHook {
        void after(int index) throws Exception;
    }

    /**
     * 真实SQL执行后注入故障或暂停，用独立连接验证事务隔离和回滚。
     */
    private Connection interceptUpdates(Connection raw, UpdateHook hook) throws SQLException {
        var connection = mock(Connection.class, delegatesTo(raw));
        var updates = new AtomicInteger();
        doAnswer(call -> {
            var statement = raw.prepareStatement(call.getArgument(0, String.class));
            var intercepted = mock(PreparedStatement.class, delegatesTo(statement));
            doAnswer(update -> {
                int affected = statement.executeUpdate();
                hook.after(updates.incrementAndGet());
                return affected;
            }).when(intercepted).executeUpdate();
            return intercepted;
        }).when(connection).prepareStatement(startsWith("UPDATE og_metadata_document SET content_hash="));
        return connection;
    }

    private MetadataDatabase using(Connection connection) throws SQLException {
        return using(connection, null);
    }

    private MetadataDatabase using(Connection connection, CountDownLatch readAfter) throws SQLException {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(connection).thenAnswer(call -> {
            if (readAfter != null && !readAfter.await(2, TimeUnit.SECONDS)) {
                throw new SQLException("测试等待提交后回读超时");
            }
            return support.pool.getConnection();
        });
        var dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL;
        return new MetadataDatabase(source, dialect, 3);
    }

    @Test
    void apply_failureAfterSecondUpdate_rollsBackEveryReplacement() throws Exception {
        var before = support.database.snapshot(TOKEN);
        var raw = support.pool.getConnection();
        var connection = interceptUpdates(raw, index -> {
            if (index == 2) throw new SQLException("测试到期更新中断", "42000");
        });
        assertThrows(MetadataFailure.class, () -> apply(using(connection)));
        verify(connection).rollback();
        verify(connection, never()).commit();
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
        assertEquals(ExpirationRecovery.State.ORIGINAL, review(support.database).state());
        assertFalse(apply(support.database).reused());
        assertExpired(support.database);
    }

    @Test
    void apply_lostCommitResponse_doesNotReplayAndOriginalPlanRecovers() throws Exception {
        var raw = support.pool.getConnection();
        var connection = mock(Connection.class, delegatesTo(raw));
        doAnswer(call -> {
            raw.commit();
            throw new SQLException("测试提交响应丢失", "08006");
        }).when(connection).commit();
        var error = assertThrows(MetadataFailure.class, () -> apply(using(connection)));
        assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, error.reason());
        verify(connection, times(1)).commit();
        try (var second = new MetadataTestSupport()) {
            assertEquals(ExpirationRecovery.State.COMPLETED, review(second.database).state());
            assertTrue(apply(second.database).reused());
            assertExpired(second.database);
        }
    }

    @Test
    void apply_thawWaitsForCommit_andLostFreezePreventsSuccessConfirmation() throws Exception {
        var updated = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thawed = new CountDownLatch(1);
        var raw = support.pool.getConnection();
        var connection = interceptUpdates(raw, index -> {
            if (index == 1) {
                updated.countDown();
                if (!release.await(2, TimeUnit.SECONDS)) throw new IOException("测试等待更新释放超时");
            }
        });
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var applying = executor.submit(() -> apply(using(connection, thawed)));
            try {
                assertTrue(updated.await(2, TimeUnit.SECONDS));
                var reader = store(second.database);
                assertEquals(2, reader.query(MetadataMigrationTest.GRAPH, fixture.query(), 2).revision());
                assertEquals(3, reader.query(MetadataMigrationTest.GRAPH, fixture.query(), 3).revision());
                var thawing = executor.submit(() -> {
                    var status = second.database.thaw(TOKEN);
                    thawed.countDown();
                    return status;
                });
                assertThrows(TimeoutException.class, () -> thawing.get(150, TimeUnit.MILLISECONDS));
                release.countDown();
                assertFalse(thawing.get(3, TimeUnit.SECONDS).frozen());
                // 事务已经完整提交，但回读前冻结被外部解除，不能向调用方报告已确认完成。
                var failure = assertThrows(ExecutionException.class, () -> applying.get(3, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                second.database.freeze(TOKEN);
                assertTrue(apply(second.database).reused());
                assertExpired(second.database);
            } finally {
                release.countDown();
                thawed.countDown();
            }
        }
    }

    @Test
    void apply_concurrentIdenticalPlans_commitOnceAndReturnCompletedResult() throws Exception {
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> apply(support.database));
            var other = executor.submit(() -> apply(second.database));
            var a = first.get(5, TimeUnit.SECONDS);
            var b = other.get(5, TimeUnit.SECONDS);
            assertNotEquals(a.reused(), b.reused());
            assertEquals(a.snapshot(), b.snapshot());
            assertExpired(second.database);
        }
    }

    @Test
    void apply_mixedPartialStateIsRejected_withoutFinishingUnapprovedWrites() throws Exception {
        String key = ".workbench/query-history/" + MetadataMigrationTest.GRAPH + "/" + fixture.query() + "/2.json";
        byte[] receipt = java.nio.file.Files.readAllBytes(fixture.result().resolve("data").resolve(key));
        String hash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(receipt));
        try (var connection = support.pool.getConnection(); var statement = connection.prepareStatement(
                "UPDATE og_metadata_document SET content_hash=?,payload=? WHERE document_key=?")) {
            statement.setString(1, hash);
            statement.setBytes(2, receipt);
            statement.setString(3, key);
            assertEquals(1, statement.executeUpdate());
        }
        var before = support.database.snapshot(TOKEN);
        assertThrows(IOException.class, () -> apply(support.database));
        var partial = review(support.database);
        assertEquals(ExpirationRecovery.State.CONFLICT, partial.state());
        assertFalse(partial.resumable());
        assertEquals(1, partial.documents().awaiting());
        assertEquals(1, partial.documents().applied());
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
        assertEquals(3, store(support.database).query(MetadataMigrationTest.GRAPH, fixture.query(), 3).revision());
    }

    @Test
    void review_wrongTokenUnfrozenAndCorruptStorage_returnsNoSuccessfulAssessment() throws Exception {
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.reviewDatabaseExpiration(support.database,
                fixture.source(), fixture.planFile(), UUID.randomUUID().toString(), fixture.digest()));
        support.database.thaw(TOKEN);
        assertThrows(IllegalStateException.class, () -> review(support.database));
        support.database.freeze(TOKEN);
        try (var connection = support.pool.getConnection(); var statement = connection.prepareStatement(
                "UPDATE og_metadata_document SET content_hash=? WHERE document_key=?")) {
            statement.setString(1, "0".repeat(64));
            statement.setString(2, MetadataMigrationTest.GRAPH + ".json");
            assertEquals(1, statement.executeUpdate());
        }
        assertThrows(IOException.class, () -> review(support.database));
    }
}
