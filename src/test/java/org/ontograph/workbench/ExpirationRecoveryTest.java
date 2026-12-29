package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.storage.ExpirationRecovery;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataMigration;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 所有状态均在临时目录检查；完整目录字节对比证明检查没有代替应用或清除恢复证据。
 */
class ExpirationRecoveryTest {
    @TempDir
    Path root;
    private static final String TOKEN = MetadataMigrationTest.TOKEN;
    private static final String MARKER = ".query-expiration-pending";

    private ExpirationRecovery.Assessment review(DatabaseExpirationTest.Fixture fixture) throws Exception {
        var before = DatabaseExpirationTest.files(root);
        var report = MetadataSnapshots.reviewFileExpiration(fixture.state(), fixture.source(), fixture.planFile(),
                TOKEN, fixture.digest());
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(root));
        return report.assessment();
    }

    private void apply(DatabaseExpirationTest.Fixture fixture) throws IOException {
        MetadataSnapshots.expireFile(fixture.state(), fixture.source(), fixture.planFile(), TOKEN,
                fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY));
    }

    @Test
    void review_originalAndCompleted_bindExactDigestsWithoutChangingAnyFiles() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var original = review(fixture);
        assertEquals(ExpirationRecovery.State.ORIGINAL, original.state());
        assertTrue(original.resumable());
        assertEquals(2, original.documents().awaiting());
        assertEquals(0, original.documents().applied());
        assertEquals(MetadataSnapshots.inspect(fixture.source()).digest(), original.sourceDigest());
        assertEquals(original.sourceDigest(), original.observedDigest());
        assertEquals(MetadataSnapshots.inspect(fixture.result()).digest(), original.resultDigest());
        apply(fixture);
        var complete = review(fixture);
        assertEquals(ExpirationRecovery.State.COMPLETED, complete.state());
        assertEquals(complete.resultDigest(), complete.observedDigest());
        assertEquals(2, complete.documents().applied());
        assertEquals(ExpirationRecovery.Journal.NONE, complete.journal());
        var a = MetadataSnapshots.reviewFileExpiration(fixture.state(), fixture.source(), fixture.planFile(),
                TOKEN, fixture.digest());
        assertEquals(a, MetadataSnapshots.reviewFileExpiration(fixture.state(), fixture.source(), fixture.planFile(),
                TOKEN, fixture.digest()));
        String json = new ObjectMapper().writeValueAsString(a);
        for (String value : new String[]{"MATCH", "中文历史", TOKEN, fixture.query(), fixture.state().toString()}) {
            assertFalse(json.contains(value));
        }
        assertTrue(MetadataMaintenance.fileStatus(fixture.state()).frozen());
    }

    @Test
    void review_interruptedFirstReplacement_classifiesPartialButLeavesJournalAndBodiesUntouched() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        FileExpirationTest.interrupt(fixture, "1", root.resolve("worker.log"));
        var partial = review(fixture);
        assertEquals(ExpirationRecovery.State.PARTIAL, partial.state());
        assertEquals(ExpirationRecovery.Journal.MATCHED, partial.journal());
        assertTrue(partial.resumable());
        assertEquals(1, partial.documents().awaiting());
        assertEquals(1, partial.documents().applied());
        assertTrue(Files.exists(fixture.state().resolve(MARKER)));
        assertNotEquals(partial.observedDigest(), partial.sourceDigest());
        assertNotEquals(partial.observedDigest(), partial.resultDigest());
        Path marker = fixture.state().resolve(MARKER);
        byte[] saved = Files.readAllBytes(marker);
        Files.delete(marker);
        var unjournaled = review(fixture);
        assertEquals(ExpirationRecovery.State.CONFLICT, unjournaled.state());
        assertFalse(unjournaled.resumable());
        Files.write(marker, saved);
        apply(fixture);
        assertEquals(ExpirationRecovery.State.COMPLETED, review(fixture).state());
    }

    @Test
    void review_beforeFirstReplacementAndAfterLastReplacement_keepsMatchedJournal() throws Exception {
        for (String boundary : new String[]{"marker", "2"}) {
            Path folder = Files.createDirectory(root.resolve(boundary));
            var fixture = DatabaseExpirationTest.fixture(folder);
            FileExpirationTest.interrupt(fixture, boundary, folder.resolve("worker.log"));
            var assessment = review(fixture);
            assertEquals(boundary.equals("marker") ? ExpirationRecovery.State.ORIGINAL
                    : ExpirationRecovery.State.COMPLETED, assessment.state());
            assertEquals(ExpirationRecovery.Journal.MATCHED, assessment.journal());
            assertTrue(Files.exists(fixture.state().resolve(MARKER)));
            assertTrue(assessment.resumable());
        }
    }

    @Test
    void review_changedMissingAndExtraDocuments_areReportedAsConflictsWithoutPartialApplication() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        Path draft = fixture.state().resolve(".workbench/drafts/" + MetadataMigrationTest.GRAPH + ".json");
        byte[] saved = Files.readAllBytes(draft);
        Files.writeString(draft, "malformed-private-body");
        var changed = review(fixture);
        assertEquals(ExpirationRecovery.State.CONFLICT, changed.state());
        assertEquals(1, changed.documents().unexpected());
        assertFalse(new ObjectMapper().writeValueAsString(changed).contains("malformed-private-body"));
        Files.delete(draft);
        assertEquals(1, review(fixture).documents().missing());
        Files.write(draft, saved);
        Files.writeString(fixture.state().resolve("extra.json"), "{}");
        var extra = review(fixture);
        assertEquals(ExpirationRecovery.State.CONFLICT, extra.state());
        assertEquals(1, extra.documents().extra());
        assertFalse(extra.resumable());
    }

    @Test
    void review_otherOperationAndMalformedJournal_neverClaimResumable() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        FileExpirationTest.interrupt(fixture, "1", root.resolve("worker.log"));
        Path marker = fixture.state().resolve(MARKER);
        var json = new ObjectMapper();
        var value = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(marker.toFile());
        value.put("planDigest", "0".repeat(64));
        Files.write(marker, json.writeValueAsBytes(value));
        var other = review(fixture);
        assertEquals(ExpirationRecovery.Journal.OTHER_OPERATION, other.journal());
        assertEquals(ExpirationRecovery.State.CONFLICT, other.state());
        assertFalse(other.resumable());
        Files.writeString(marker, "invalid-json");
        var before = DatabaseExpirationTest.files(root);
        assertThrows(IOException.class, () -> review(fixture));
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(root));
        Files.delete(marker);
        Files.createSymbolicLink(marker, fixture.planFile());
        assertThrows(IOException.class, () -> review(fixture));
        Files.delete(marker);
        Files.createDirectory(marker);
        assertThrows(IOException.class, () -> review(fixture));
    }

    @Test
    void review_wrongFreezeDigestOrPath_isRejectedBeforeReturningAnAssessment() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        assertThrows(IOException.class, () -> MetadataSnapshots.reviewFileExpiration(fixture.state(), fixture.source(),
                fixture.planFile(), TOKEN, "0".repeat(64)));
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.reviewFileExpiration(
                fixture.state(), fixture.source(), fixture.planFile(), UUID.randomUUID().toString(), fixture.digest()));
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        assertThrows(IllegalStateException.class, () -> review(fixture));
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        Path link = root.resolve("link");
        Files.createSymbolicLink(link, fixture.state());
        assertThrows(IOException.class, () -> MetadataSnapshots.reviewFileExpiration(link, fixture.source(),
                fixture.planFile(), TOKEN, fixture.digest()));
        assertFalse(Files.exists(fixture.state().resolve(MARKER)));
    }

    @Test
    void review_invalidDatabasePlan_neverConnectsToDatabase() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        var dataSource = mock(DataSource.class);
        var database = new MetadataDatabase(dataSource, MetadataDatabase.Dialect.POSTGRESQL, 3);
        assertThrows(IOException.class, () -> MetadataSnapshots.reviewDatabaseExpiration(database,
                fixture.source(), fixture.planFile(), TOKEN, "0".repeat(64)));
        verifyNoInteractions(dataSource);
    }

    @Test
    void review_noCandidates_isAlreadyCompleteAndDoesNotCreateJournal() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        Path plan = root.resolve("no-candidates.json");
        var planned = MetadataSnapshots.expirationPlan(fixture.source(), plan, 100,
                UUID.randomUUID().toString(), "2026-12-14T00:00:00Z");
        var before = DatabaseExpirationTest.files(root);
        var result = MetadataSnapshots.reviewFileExpiration(fixture.state(), fixture.source(), plan, TOKEN,
                planned.digest()).assessment();
        assertEquals(ExpirationRecovery.State.COMPLETED, result.state());
        assertEquals(0, result.documents().awaiting());
        assertEquals(0, result.documents().applied());
        assertEquals(result.sourceDigest(), result.resultDigest());
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(root));
    }

    @Test
    void cli_conflictOutputsReportAndFails_withoutModifyingState() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        Files.writeString(fixture.state().resolve("extra.json"), "{}");
        var before = DatabaseExpirationTest.files(root);
        var bytes = new ByteArrayOutputStream();
        var prior = System.out;
        try (var output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            assertThrows(IllegalStateException.class, () -> MetadataMigration.main(new String[]{
                    "file-query-expiration-review", fixture.state().toString(), fixture.source().toString(),
                    fixture.planFile().toString(), TOKEN, fixture.digest()}));
        } finally {
            System.setOut(prior);
        }
        String printed = bytes.toString(StandardCharsets.UTF_8);
        var json = new ObjectMapper().readTree(printed.substring("METADATA_MIGRATION ".length()));
        assertEquals("CONFLICT", json.get("assessment").get("state").textValue());
        assertFalse(json.get("assessment").get("resumable").booleanValue());
        DatabaseExpirationTest.assertBytes(before, DatabaseExpirationTest.files(root));
    }
}
