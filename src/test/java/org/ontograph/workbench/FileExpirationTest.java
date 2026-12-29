package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FILE维护只做有标记的前向恢复，使用独立进程验证落盘后退出，不假定多文件事务。
 */
class FileExpirationTest {
    @TempDir
    Path root;
    private static final String TOKEN = MetadataMigrationTest.TOKEN;
    private static final String MARKER = ".query-expiration-pending";

    private MetadataSnapshots.ExpirationResult apply(DatabaseExpirationTest.Fixture fixture) throws IOException {
        return MetadataSnapshots.expireFile(fixture.state(), fixture.source(), fixture.planFile(), TOKEN,
                fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY));
    }

    static void interrupt(DatabaseExpirationTest.Fixture fixture, String boundary, Path log) throws Exception {
        String agent = Path.of(org.mockito.Mockito.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + agent, "-cp", System.getProperty("surefire.test.class.path"),
                FileExpirationWorker.class.getName(),
                fixture.state().toString(), fixture.source().toString(), fixture.planFile().toString(),
                fixture.digest(), boundary).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "独立维护测试进程超时");
            assertEquals(29, child.exitValue(), Files.readString(log));
            assertTrue(Files.readString(log).contains("FILE_EXPIRATION_INTERRUPTED " + boundary));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    private void assertFinished(DatabaseExpirationTest.Fixture fixture) throws Exception {
        var store = new WorkbenchStore(fixture.state(), new ObjectMapper());
        assertEquals(4, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
        assertEquals(1, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 1).revision());
        for (int revision : new int[]{2, 3}) {
            assertThrows(QueryAssets.RevisionExpired.class,
                    () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), revision));
        }
        assertEquals(1, store.board("foreign", "default").content().cards().getFirst().queryRevision());
        assertTrue(MetadataMaintenance.fileStatus(fixture.state()).frozen());
        assertFalse(Files.exists(fixture.state().resolve(MARKER)));
    }

    @Test
    void apply_matchesOfflineResult_andCompletedRetryPreservesAllBytes() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var source = DatabaseExpirationTest.files(fixture.source());
        byte[] plan = Files.readAllBytes(fixture.planFile());
        var first = apply(fixture);
        assertFalse(first.reused());
        assertEquals(MetadataSnapshots.inspect(fixture.result()), first.snapshot());
        assertFinished(fixture);
        var complete = DatabaseExpirationTest.files(fixture.state());
        var again = apply(fixture);
        assertTrue(again.reused());
        assertEquals(first.snapshot(), again.snapshot());
        DatabaseExpirationTest.assertBytes(complete, DatabaseExpirationTest.files(fixture.state()));
        DatabaseExpirationTest.assertBytes(source, DatabaseExpirationTest.files(fixture.source()));
        assertArrayEquals(plan, Files.readAllBytes(fixture.planFile()));
        assertEquals(first.snapshot(), MetadataSnapshots.exportFile(fixture.state(), root.resolve("returned"), TOKEN));
        assertFalse(MetadataMaintenance.thawFile(fixture.state(), TOKEN).frozen());
    }

    @Test
    void apply_invalidApprovalOrFreeze_preservesOriginalState() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var before = DatabaseExpirationTest.files(fixture.state());
        for (var capabilities : List.of(Set.<String>of(), Set.of("unknown-reader"))) {
            assertThrows(IOException.class, () -> MetadataSnapshots.expireFile(fixture.state(), fixture.source(),
                    fixture.planFile(), TOKEN, fixture.digest(), capabilities));
        }
        assertThrows(IOException.class, () -> MetadataSnapshots.expireFile(fixture.state(), fixture.source(),
                fixture.planFile(), TOKEN, "0".repeat(64), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.expireFile(fixture.state(), fixture.source(),
                fixture.planFile(), UUID.randomUUID().toString(), fixture.digest(),
                Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        assertThrows(IllegalStateException.class, () -> apply(fixture));
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
    }

    @Test
    void apply_newQueryHeadRejectsStalePlan_withoutWritingMarker() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        var store = new WorkbenchStore(fixture.state(), new ObjectMapper());
        var head = store.query(MetadataMigrationTest.GRAPH, fixture.query());
        store.query(MetadataMigrationTest.GRAPH, fixture.query(), 4, head.content(), head.validation());
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        var before = DatabaseExpirationTest.files(fixture.state());
        assertThrows(IOException.class, () -> apply(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
    }

    @Test
    void apply_newCrossGraphPinRejectsStalePlan_withoutExpiringReference() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        var card = new WorkbenchDocuments.Card("later", "新增固定", MetadataMigrationTest.GRAPH,
                null, "{}", "table", 12, 320, fixture.query(), 2L, null, null);
        new WorkbenchStore(fixture.state(), new ObjectMapper()).board("another", "default", 0,
                new WorkbenchDocuments.Dashboard("另一个图", List.of(card)));
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        var before = DatabaseExpirationTest.files(fixture.state());
        assertThrows(IOException.class, () -> apply(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
    }

    @Test
    void apply_processExitAfterMarker_recoversFromOriginalBodies() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "marker", root.resolve("worker.log"));
        assertTrue(Files.exists(fixture.state().resolve(MARKER)));
        assertEquals(2, new WorkbenchStore(fixture.state(), new ObjectMapper())
                .query(MetadataMigrationTest.GRAPH, fixture.query(), 2).revision());
        assertFalse(apply(fixture).reused());
        assertFinished(fixture);
    }

    @Test
    void apply_processExitAfterFirstReplacement_blocksOtherMaintenanceAndResumes() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "1", root.resolve("worker.log"));
        assertEquals(MetadataFailure.Reason.STORE_FROZEN,
                assertThrows(MetadataFailure.class,
                        () -> MetadataMaintenance.thawFile(fixture.state(), TOKEN)).reason());
        var store = new WorkbenchStore(fixture.state(), new ObjectMapper());
        assertThrows(QueryAssets.RevisionExpired.class,
                () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), 2));
        assertEquals(3, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 3).revision());
        assertEquals(MetadataFailure.Reason.STORE_FROZEN, assertThrows(MetadataFailure.class,
                () -> store.draft(MetadataMigrationTest.GRAPH, 2,
                        store.draft(MetadataMigrationTest.GRAPH).content())).reason());
        assertThrows(IOException.class,
                () -> MetadataSnapshots.exportFile(fixture.state(), root.resolve("partial"), TOKEN));
        assertFalse(Files.exists(root.resolve("partial")));
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(fixture.source(), fixture.state(), TOKEN));
        assertFalse(apply(fixture).reused());
        assertFinished(fixture);
    }

    @Test
    void apply_processExitAfterAllReplacements_clearsMarkerAndReusesCompleteResult() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "2", root.resolve("worker.log"));
        assertTrue(Files.exists(fixture.state().resolve(MARKER)));
        assertTrue(apply(fixture).reused());
        assertFinished(fixture);
    }

    @Test
    void apply_partialWithoutJournalIsRejected_andCannotBeAssumedCompleted() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        String key = ".workbench/query-history/" + MetadataMigrationTest.GRAPH + "/" + fixture.query() + "/2.json";
        Files.write(fixture.state().resolve(key), Files.readAllBytes(fixture.result().resolve("data").resolve(key)));
        var before = DatabaseExpirationTest.files(fixture.state());
        assertThrows(IOException.class, () -> apply(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
    }

    @Test
    void apply_corruptOrMismatchedJournalCannotAuthorizeRecovery() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "1", root.resolve("worker.log"));
        Path marker = fixture.state().resolve(MARKER);
        byte[] original = Files.readAllBytes(marker);
        for (String invalid : List.of("null", "{}", "x".repeat(4097))) {
            Files.writeString(marker, invalid);
            var before = DatabaseExpirationTest.files(fixture.state());
            assertThrows(IOException.class, () -> apply(fixture));
            assertThrows(MetadataFailure.class, () -> MetadataMaintenance.thawFile(fixture.state(), TOKEN));
            DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
        }
        Files.delete(marker);
        Files.createDirectory(marker);
        assertThrows(IOException.class, () -> apply(fixture));
        assertThrows(IOException.class,
                () -> MetadataSnapshots.exportFile(fixture.state(), root.resolve("directory-marker"), TOKEN));
        assertFalse(Files.exists(root.resolve("directory-marker")));
        assertThrows(MetadataFailure.class, () -> MetadataMaintenance.thawFile(fixture.state(), TOKEN));
        Files.delete(marker);
        var json = new ObjectMapper();
        var altered = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(original);
        altered.put("planDigest", "0".repeat(64));
        Files.write(marker, json.writeValueAsBytes(altered));
        var before = DatabaseExpirationTest.files(fixture.state());
        assertThrows(IOException.class, () -> apply(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
        Files.write(marker, original);
        assertFalse(apply(fixture).reused());
        assertFinished(fixture);
    }

    @Test
    void apply_unrelatedDamageDuringRecovery_stopsBeforeAnyFurtherWrite() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "1", root.resolve("worker.log"));
        Path draft = fixture.state().resolve(".workbench/drafts/" + MetadataMigrationTest.GRAPH + ".json");
        byte[] original = Files.readAllBytes(draft);
        Files.writeString(draft, "{}\n");
        var before = DatabaseExpirationTest.files(fixture.state());
        assertThrows(IOException.class, () -> apply(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
        Files.write(draft, original);
        apply(fixture);
        assertFinished(fixture);
    }

    @Test
    void apply_symlinksAndOverlappingPaths_areRejected() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        Path link = root.resolve("state-link");
        Files.createSymbolicLink(link, fixture.state());
        assertThrows(IOException.class, () -> MetadataSnapshots.expireFile(link, fixture.source(), fixture.planFile(),
                TOKEN, fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        assertThrows(IOException.class, () -> MetadataSnapshots.expireFile(fixture.source(), fixture.source(),
                fixture.planFile(), TOKEN, fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        Path inside = fixture.state().resolve("plan");
        Files.copy(fixture.planFile(), inside);
        assertThrows(IOException.class, () -> MetadataSnapshots.expireFile(fixture.state(), fixture.source(), inside,
                TOKEN, fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        Files.delete(inside);
        interrupt(fixture, "marker", root.resolve("worker.log"));
        Path marker = fixture.state().resolve(MARKER);
        byte[] saved = Files.readAllBytes(marker);
        Files.delete(marker);
        Files.createSymbolicLink(marker, fixture.planFile());
        assertThrows(IOException.class, () -> apply(fixture));
        assertThrows(MetadataFailure.class, () -> MetadataMaintenance.thawFile(fixture.state(), TOKEN));
        Files.delete(marker);
        Files.write(marker, saved);
        apply(fixture);
        assertFinished(fixture);
    }

    @Test
    void apply_pendingMarkerCannotBeBypassedByRemovingFreezeFile() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        interrupt(fixture, "1", root.resolve("worker.log"));
        Path frozen = fixture.state().resolve(".metadata-frozen");
        byte[] saved = Files.readAllBytes(frozen);
        Files.delete(frozen);
        assertThrows(MetadataFailure.class, () -> MetadataMaintenance.freezeFile(fixture.state(), TOKEN));
        var store = new WorkbenchStore(fixture.state(), new ObjectMapper());
        assertThrows(MetadataFailure.class,
                () -> store.draft(MetadataMigrationTest.GRAPH, 2, store.draft(MetadataMigrationTest.GRAPH).content()));
        assertThrows(IllegalStateException.class, () -> apply(fixture));
        Files.write(frozen, saved);
        apply(fixture);
        assertFinished(fixture);
    }

    @Test
    void apply_otherThreadHoldingMaintenanceLock_rejectsWithoutChangingState() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var before = DatabaseExpirationTest.files(fixture.state());
        try (var permit = MetadataMaintenance.exclusive(fixture.state());
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocked = executor.submit(() -> assertThrows(MetadataFailure.class, () -> apply(fixture)));
            assertEquals(MetadataFailure.Reason.STORE_BUSY, blocked.get(3, TimeUnit.SECONDS).reason());
        }
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(fixture.state()));
        apply(fixture);
        assertFinished(fixture);
    }
}
