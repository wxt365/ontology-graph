package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.*;
import org.ontograph.metadata.storage.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 独占可丢弃测试库，不能与集群演练或其他Maven测试并行运行。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class MetadataMigrationDatabaseTest {
    @TempDir
    Path root;
    MetadataTestSupport support;
    String token = MetadataMigrationTest.TOKEN;

    @BeforeEach
    void open() throws Exception {
        support = new MetadataTestSupport();
        clear();
        MetadataReaderFloorDatabaseTest.installFloorTable(support);
    }

    @AfterEach
    void close() throws Exception {
        try {
            clear();
        } finally {
            support.close();
        }
    }

    void clear() throws Exception {
        try (var connection = support.pool.getConnection(); var stmt = connection.createStatement()) {
            stmt.executeUpdate("UPDATE og_metadata_version SET version=2 WHERE singleton_id=1");
            stmt.executeUpdate("DROP TABLE IF EXISTS og_metadata_reader_floor");
            stmt.executeUpdate("DELETE FROM og_metadata_document");
            stmt.executeUpdate("DELETE FROM og_metadata_graph");
            stmt.executeUpdate("UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1");
        }
    }

    @Test
    void roundTrip_importIsIdempotentAndReverseMigrationIncludesNewDatabaseRevision() throws Exception {
        var f = MetadataMigrationTest.fixture(root.resolve("source"));
        MetadataMaintenance.freezeFile(f.state(), token);
        Path bundle = root.resolve("bundle");
        var source = MetadataSnapshots.exportFile(f.state(), bundle, token);
        var db = support.database;
        db.freeze(token);
        var approval = SnapshotImportAdmissionTest.approval(bundle);
        assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(db, bundle, token, approval));
        db.enableReaderFloor(token, SourceRef.CAPABILITY);
        assertEquals(source, MetadataSnapshots.importDatabase(db, bundle, token, approval));
        assertEquals(source, MetadataSnapshots.importDatabase(db, bundle, token, approval));
        try (var second = new MetadataTestSupport()) {
            var mappings = new MappingStore(root.resolve("unused"), new ObjectMapper(), second.database);
            assertEquals(1, mappings.current(MetadataMigrationTest.GRAPH).version());
            var wb = new WorkbenchStore(root.resolve("unused"), new ObjectMapper(), second.database);
            var draft = wb.draft(MetadataMigrationTest.GRAPH);
            assertEquals(MetadataFailure.Reason.STORE_FROZEN, assertThrows(MetadataFailure.class, () -> wb.draft(MetadataMigrationTest.GRAPH, draft.revision(), draft.content())).reason());
            db.thaw(token);
            wb.draft(MetadataMigrationTest.GRAPH, draft.revision(), draft.content());
            db.freeze(token);
            Path reverse = root.resolve("reverse");
            MetadataSnapshots.exportDatabase(db, reverse, token);
            Path restored = root.resolve("restored");
            MetadataSnapshots.importFile(reverse, restored, token, SnapshotImportAdmissionTest.approval(reverse));
            assertEquals(3, new WorkbenchStore(restored, new ObjectMapper()).draft(MetadataMigrationTest.GRAPH).revision());
            // 新写入后不能用旧备份覆盖；失败后仍保留完整的新修订。
            assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(db, bundle, token, approval));
            assertEquals(3, wb.draft(MetadataMigrationTest.GRAPH).revision());
        }
    }

    @Test
    void freeze_waitsForAcceptedTransactionAndWrongTokenCannotThawOrImport() throws Exception {
        var db = support.database;
        String graph = MetadataTestSupport.graph();
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accepted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var write = executor.submit(() -> db.transactionIo(Set.of(graph), () -> {
                accepted.countDown();
                try {
                    if (!release.await(2, TimeUnit.SECONDS)) throw new IOException("夹具等待超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                db.write(graph, graph + ".json", "已提交".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return true;
            }));
            assertTrue(accepted.await(2, TimeUnit.SECONDS));
            var freeze = executor.submit(() -> second.database.freeze(token));
            assertThrows(TimeoutException.class, () -> freeze.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(write.get(3, TimeUnit.SECONDS));
            assertTrue(freeze.get(3, TimeUnit.SECONDS).frozen());
            assertNotNull(second.database.read(graph + ".json", 100));
            assertEquals(MetadataFailure.Reason.STORE_FROZEN, assertThrows(MetadataFailure.class, () -> second.database.transactionIo(Set.of(graph), () -> true)).reason());
            assertThrows(IllegalStateException.class, () -> db.thaw(UUID.randomUUID().toString()));
            assertThrows(IllegalStateException.class, () -> db.snapshot(UUID.randomUUID().toString()));
            assertTrue(db.maintenanceStatus().frozen());
        }
    }

    @Test
    void schemaUpgrade_incompatibleVersionRefusesStartupAndCanReadAgainAfterRestoration() throws Exception {
        try (var connection = support.pool.getConnection(); var stmt = connection.createStatement()) {
            stmt.executeUpdate("UPDATE og_metadata_version SET version=1 WHERE singleton_id=1");
            try {
                assertThrows(IllegalStateException.class, () -> support.database.verify());
            } finally {
                stmt.executeUpdate("UPDATE og_metadata_version SET version=2 WHERE singleton_id=1");
            }
        }
        assertDoesNotThrow(() -> support.database.verify());
    }

    @Test
    void confirmedReceiptImport_requiresApprovalAndFrozenTarget_andReadsAcrossPools() throws Exception {
        var fixture = SnapshotImportAdmissionTest.receiptFixture(root);
        var approval = SnapshotImportAdmissionTest.approval(fixture.bundle());
        var db = support.database;
        assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(db, fixture.bundle(), token));
        db.freeze(token);
        db.enableReaderFloor(token, SourceRef.CAPABILITY);
        db.thaw(token);
        assertThrows(IllegalStateException.class,
                () -> MetadataSnapshots.importDatabase(db, fixture.bundle(), token, approval));
        db.freeze(token);
        assertTrue(db.snapshot(token).isEmpty());
        var imported = MetadataSnapshots.importDatabase(db, fixture.bundle(), token, approval);
        assertEquals(imported, MetadataSnapshots.importDatabase(db, fixture.bundle(), token, approval));
        try (var second = new MetadataTestSupport()) {
            var store = new WorkbenchStore(root.resolve("unused"), new ObjectMapper(), second.database);
            assertEquals(3, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
            assertEquals(1, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 1).revision());
            assertThrows(QueryAssets.RevisionExpired.class,
                    () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), 2));
            assertTrue(second.database.maintenanceStatus().frozen());
        }
        Path reverse = root.resolve("reverse");
        assertEquals(imported, MetadataSnapshots.exportDatabase(db, reverse, token));
        Path restored = root.resolve("restored");
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(reverse, restored, token));
        assertFalse(Files.exists(restored));
        assertEquals(imported, MetadataSnapshots.importFile(reverse, restored, token,
                SnapshotImportAdmissionTest.approval(reverse)));
    }

    @Test
    void confirmedReceiptImport_wrongTokenOrNewerTarget_preventsAnyOverwrite() throws Exception {
        var fixture = SnapshotImportAdmissionTest.receiptFixture(root);
        var approval = SnapshotImportAdmissionTest.approval(fixture.bundle());
        var db = support.database;
        db.freeze(token);
        db.enableReaderFloor(token, SourceRef.CAPABILITY);
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.importDatabase(
                db, fixture.bundle(), UUID.randomUUID().toString(), approval));
        assertTrue(db.snapshot(token).isEmpty());
        MetadataSnapshots.importDatabase(db, fixture.bundle(), token, approval);
        db.thaw(token);
        var store = new WorkbenchStore(root.resolve("unused"), new ObjectMapper(), db);
        var head = store.query(MetadataMigrationTest.GRAPH, fixture.query());
        store.query(MetadataMigrationTest.GRAPH, fixture.query(), 3, head.content(), head.validation());
        db.freeze(token);
        var before = db.snapshot(token);
        assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(db, fixture.bundle(), token, approval));
        var after = db.snapshot(token);
        assertEquals(before.keySet(), after.keySet());
        for (String key : before.keySet()) assertArrayEquals(before.get(key), after.get(key));
        assertEquals(4, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
        assertTrue(db.maintenanceStatus().frozen());
    }
}
