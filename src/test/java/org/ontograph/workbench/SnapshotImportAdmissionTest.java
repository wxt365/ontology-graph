package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 导入确认先于目标写入；所有FILE目标都是新建的独立临时状态。
 */
class SnapshotImportAdmissionTest {
    @TempDir
    Path root;
    private final ObjectMapper json = new ObjectMapper();

    record ReceiptFixture(Path state, Path bundle, String query) {
    }

    static ReceiptFixture receiptFixture(Path root) throws Exception {
        var original = MetadataMigrationTest.fixture(root.resolve("source-state"));
        var store = new WorkbenchStore(original.state(), new ObjectMapper());
        var query = store.query(MetadataMigrationTest.GRAPH, original.query());
        store.query(MetadataMigrationTest.GRAPH, original.query(), 2, query.content(), query.validation());
        MetadataMaintenance.freezeFile(original.state(), MetadataMigrationTest.TOKEN);
        Path source = root.resolve("source-bundle");
        MetadataSnapshots.exportFile(original.state(), source, MetadataMigrationTest.TOKEN);
        Path planFile = root.resolve("plan.json");
        var plan = MetadataSnapshots.expirationPlan(source, planFile, 1,
                UUID.randomUUID().toString(), "2026-12-13T00:00:00Z");
        Path bundle = root.resolve("receipt-bundle");
        MetadataSnapshots.expire(source, planFile, bundle, plan.digest());
        return new ReceiptFixture(original.state(), bundle, original.query());
    }

    static MetadataSnapshots.ImportApproval approval(Path bundle) throws Exception {
        var review = MetadataSnapshots.reviewImport(bundle);
        return new MetadataSnapshots.ImportApproval(
                review.snapshot().digest(), Set.copyOf(review.requiredCapabilities()));
    }

    private Map<String, String> hashes(Path folder) throws Exception {
        var result = new TreeMap<String, String>();
        try (var files = Files.walk(folder)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                result.put(folder.relativize(file).toString(), HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    @Test
    void review_infersCapabilities_andPlainImportCannotCreateReceiptTarget() throws Exception {
        var fixture = receiptFixture(root);
        var before = hashes(fixture.bundle());
        var review = MetadataSnapshots.reviewImport(fixture.bundle());
        assertEquals(MetadataSnapshots.inspect(fixture.bundle()), review.snapshot());
        assertEquals(java.util.List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY), review.requiredCapabilities());
        assertTrue(review.confirmationRequired());
        Path target = root.resolve("target");
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), target, MetadataMigrationTest.TOKEN));
        assertFalse(Files.exists(target));
        assertEquals(before, hashes(fixture.bundle()));
    }

    @Test
    void import_missingUnknownOrWrongDigestConfirmation_neverConnectsToDatabase() throws Exception {
        var fixture = receiptFixture(root);
        var source = mock(DataSource.class);
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3);
        var review = MetadataSnapshots.reviewImport(fixture.bundle());
        assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(
                database, fixture.bundle(), MetadataMigrationTest.TOKEN));
        for (var approval : java.util.List.of(
                new MetadataSnapshots.ImportApproval("0".repeat(64), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)),
                new MetadataSnapshots.ImportApproval(review.snapshot().digest(), Set.of()),
                new MetadataSnapshots.ImportApproval(review.snapshot().digest(), Set.of("unknown-capability")))) {
            assertThrows(IOException.class, () -> MetadataSnapshots.importDatabase(
                    database, fixture.bundle(), MetadataMigrationTest.TOKEN, approval));
            Path target = root.resolve(UUID.randomUUID().toString());
            assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                    fixture.bundle(), target, MetadataMigrationTest.TOKEN, approval));
            assertFalse(Files.exists(target));
        }
        verifyNoInteractions(source);
    }

    @Test
    void import_confirmedReceiptState_canRecoverButRequiresSameFreezeTokenAndContent() throws Exception {
        var fixture = receiptFixture(root);
        var approval = approval(fixture.bundle());
        Path target = root.resolve("restored");
        var first = MetadataSnapshots.importFile(fixture.bundle(), target, MetadataMigrationTest.TOKEN, approval);
        var before = hashes(target);
        assertEquals(first, MetadataSnapshots.importFile(
                fixture.bundle(), target, MetadataMigrationTest.TOKEN, approval));
        assertEquals(before, hashes(target));
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), target, UUID.randomUUID().toString(), approval));
        var store = new WorkbenchStore(target, json);
        assertEquals(3, store.query(MetadataMigrationTest.GRAPH, fixture.query()).revision());
        assertEquals(1, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 1).revision());
        assertThrows(QueryAssets.RevisionExpired.class,
                () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), 2));
        MetadataMaintenance.thawFile(target, MetadataMigrationTest.TOKEN);
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), target, MetadataMigrationTest.TOKEN, approval));
        MetadataMaintenance.freezeFile(target, MetadataMigrationTest.TOKEN);
        assertEquals(before, hashes(target));
    }

    @Test
    void import_newSnapshotRequiresItsOwnConfirmation() throws Exception {
        var fixture = receiptFixture(root);
        var approval = approval(fixture.bundle());
        MetadataMaintenance.thawFile(fixture.state(), MetadataMigrationTest.TOKEN);
        var store = new WorkbenchStore(fixture.state(), json);
        var head = store.query(MetadataMigrationTest.GRAPH, fixture.query());
        store.query(MetadataMigrationTest.GRAPH, fixture.query(), 3, head.content(), head.validation());
        MetadataMaintenance.freezeFile(fixture.state(), MetadataMigrationTest.TOKEN);
        Path other = root.resolve("newer-source");
        MetadataSnapshots.exportFile(fixture.state(), other, MetadataMigrationTest.TOKEN);
        Path target = root.resolve("target");
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                other, target, MetadataMigrationTest.TOKEN, approval));
        assertFalse(Files.exists(target));
    }

    @Test
    void import_legacyFormatReceiptStillRequiresCapabilityConfirmation() throws Exception {
        var fixture = receiptFixture(root);
        Path manifest = fixture.bundle().resolve("manifest.json");
        ObjectNode value = (ObjectNode) json.readTree(manifest.toFile());
        value.put("format", 1);
        value.remove("requiredCapabilities");
        Files.write(manifest, json.writeValueAsBytes(value));
        var review = MetadataSnapshots.reviewImport(fixture.bundle());
        assertTrue(review.confirmationRequired());
        assertEquals(java.util.List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY), review.requiredCapabilities());
        Path target = root.resolve("target");
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), target, MetadataMigrationTest.TOKEN));
        assertFalse(Files.exists(target));
        MetadataSnapshots.importFile(fixture.bundle(), target, MetadataMigrationTest.TOKEN, approval(fixture.bundle()));
    }

    @Test
    void import_sourceOverlapOrSymlinkTarget_doesNotMutateEitherState() throws Exception {
        var fixture = receiptFixture(root);
        var approval = approval(fixture.bundle());
        var before = hashes(fixture.bundle());
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), fixture.bundle(), MetadataMigrationTest.TOKEN, approval));
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), fixture.bundle().resolve("state"), MetadataMigrationTest.TOKEN, approval));
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), root, MetadataMigrationTest.TOKEN, approval));
        Path link = root.resolve("link");
        Files.createSymbolicLink(link, fixture.state());
        var original = hashes(fixture.state());
        assertThrows(IOException.class, () -> MetadataSnapshots.importFile(
                fixture.bundle(), link, MetadataMigrationTest.TOKEN, approval));
        assertEquals(original, hashes(fixture.state()));
        assertEquals(before, hashes(fixture.bundle()));
    }

    @Test
    void import_ordinaryBundleKeepsOriginalCommandContract_andInvalidDigestIsRejected() throws Exception {
        var state = Files.createDirectory(root.resolve("state"));
        MetadataMaintenance.freezeFile(state, MetadataMigrationTest.TOKEN);
        Path bundle = root.resolve("bundle");
        var expected = MetadataSnapshots.exportFile(state, bundle, MetadataMigrationTest.TOKEN);
        var review = MetadataSnapshots.reviewImport(bundle);
        assertFalse(review.confirmationRequired());
        assertTrue(review.requiredCapabilities().isEmpty());
        assertEquals(expected, MetadataSnapshots.importFile(
                bundle, root.resolve("restored"), MetadataMigrationTest.TOKEN));
        for (String invalid : java.util.List.of("", "x", "A".repeat(64))) {
            assertThrows(IllegalArgumentException.class, () -> new MetadataSnapshots.ImportApproval(invalid, Set.of()));
        }
    }
}
