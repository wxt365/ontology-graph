package org.ontograph.workbench;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataMigration;
import org.ontograph.metadata.storage.MetadataRetention;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.metadata.storage.MetadataRetention.Decision.KEEP;
import static org.ontograph.metadata.storage.MetadataRetention.Decision.REVIEW_CANDIDATE;
import static org.ontograph.metadata.storage.MetadataRetention.Reason.*;

/**
 * 从真实FILE文档生成冻结包；发布列元数据使用既有替身，不访问Doris。
 */
class MetadataRetentionTest {
    @TempDir
    Path root;
    private final ObjectMapper json = new ObjectMapper();
    private static final String GRAPH = MetadataMigrationTest.GRAPH;
    private static final String TOKEN = MetadataMigrationTest.TOKEN;
    private static final MetadataRetention.Policy ONE = new MetadataRetention.Policy(1, 1);

    private Path bundle(Path state) throws Exception {
        MetadataMaintenance.freezeFile(state, TOKEN);
        Path bundle = root.resolve("bundle-" + UUID.randomUUID());
        MetadataSnapshots.exportFile(state, bundle, TOKEN);
        return bundle;
    }

    private MetadataRetention.Document document(MetadataRetention.Report report, String key) {
        return report.items().stream().filter(value -> value.key().equals(key)).findFirst().orElseThrow();
    }

    private void mapping(Path state, String key, long version) throws Exception {
        Path file = state.resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, json.writeValueAsBytes(new MappingStore.Published(
                version, MappingVersionsTest.schema("a"))));
    }

    private Map<String, String> hashes(Path directory) throws Exception {
        var values = new TreeMap<String, String>();
        try (var paths = Files.walk(directory)) {
            for (var file : paths.filter(Files::isRegularFile).toList()) {
                var hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
                values.put(directory.relativize(file).toString(), HexFormat.of().formatHex(hash));
            }
        }
        return values;
    }

    @Test
    void retention_emptySnapshot_returnsEmptyReadOnlyReport() throws Exception {
        Path state = Files.createDirectory(root.resolve("state"));
        Path bundle = bundle(state);
        var report = MetadataSnapshots.retention(bundle, ONE);
        assertEquals(MetadataSnapshots.inspect(bundle).digest(), report.snapshotDigest());
        assertFalse(report.deletionSupported());
        assertTrue(report.knownReferencesPresent());
        assertEquals(0, report.documents());
        assertEquals(0, report.bytes());
        assertEquals(0, report.reviewCandidates());
        assertTrue(report.items().isEmpty());
    }

    @Test
    void retention_sparseLargeVersions_usesNumericOrderAndDoesNotMutateAnySourceBytes() throws Exception {
        Path state = root.resolve("state");
        mapping(state, GRAPH + ".json", Long.MAX_VALUE);
        for (long version : new long[]{1, 9, 10, Long.MAX_VALUE}) {
            mapping(state, ".history/" + GRAPH + "/" + version + ".json", version);
        }
        Path bundle = bundle(state);
        var beforeState = hashes(state);
        var beforeBundle = hashes(bundle);
        var policy = new MetadataRetention.Policy(2, 1);
        var report = MetadataSnapshots.retention(bundle, policy);
        assertEquals(2, report.reviewCandidates());
        assertEquals(REVIEW_CANDIDATE, document(report, ".history/" + GRAPH + "/1.json").decision());
        assertEquals(REVIEW_CANDIDATE, document(report, ".history/" + GRAPH + "/9.json").decision());
        assertEquals(List.of(RECENT_POLICY), document(report, ".history/" + GRAPH + "/10.json").reasons());
        assertEquals(KEEP, document(report, GRAPH + ".json").decision());
        long expectedBytes = document(report, ".history/" + GRAPH + "/1.json").bytes()
                + document(report, ".history/" + GRAPH + "/9.json").bytes();
        assertEquals(expectedBytes, report.reviewCandidateBytes());
        assertEquals(report, MetadataSnapshots.retention(bundle, policy), "同快照和策略的报告应可重复核对");
        assertEquals(beforeState, hashes(state));
        assertEquals(beforeBundle, hashes(bundle));
        assertTrue(MetadataMaintenance.fileStatus(state).frozen());
        assertThrows(UnsupportedOperationException.class, () -> report.items().clear());
    }

    @Test
    void retention_queryContinuityCrossGraphPinsAndPublicationRecovery_overrideCountWindow() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        var store = new WorkbenchStore(fixture.state(), json);
        var schema = MappingVersionsTest.schema("a");
        new MappingStore(fixture.state(), json).publish(GRAPH, schema, 1L, MappingVersionsTest.metadata());
        var card = new WorkbenchDocuments.Card("pin", "中文固定卡片", GRAPH, null, "{}", "table", 12, 320,
                fixture.query(), 1L, 1L, "a".repeat(64));
        String boardId = UUID.randomUUID().toString();
        store.board("other", boardId, 0, new WorkbenchDocuments.Dashboard("跨图命名看板", List.of(card)));
        Path bundle = bundle(fixture.state());
        var report = MetadataSnapshots.retention(bundle, ONE);
        var history = document(report, ".workbench/query-history/" + GRAPH + "/" + fixture.query() + "/1.json");
        assertTrue(history.outsidePolicy());
        assertEquals(KEEP, history.decision());
        assertTrue(history.reasons().containsAll(List.of(CONTIGUOUS_QUERY_HISTORY, PINNED_QUERY_REVISION)));
        var oldMapping = document(report, ".history/" + GRAPH + "/1.json");
        assertTrue(oldMapping.outsidePolicy());
        assertEquals(KEEP, oldMapping.decision());
        assertTrue(oldMapping.reasons().containsAll(
                List.of(QUERY_MAPPING_VERSION, PUBLICATION_VERSION, CARD_CONFIRMED_VERSION)));
        assertEquals(0, report.reviewCandidates());
        assertEquals(2, report.retainedOutsidePolicy());
        assertTrue(report.knownReferencesPresent());
        assertEquals(KEEP, document(report,
                ".workbench/publications/" + GRAPH + "/" + fixture.prepared() + ".json").decision());
    }

    @Test
    void retention_futureAndOrphanHistories_remainRecoveryRecords() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        var workbench = new WorkbenchStore(fixture.state(), json);
        var current = workbench.query(GRAPH, fixture.query());
        var codec = new WorkbenchCodec(json);
        Path future = fixture.state().resolve(
                ".workbench/query-history/" + GRAPH + "/" + fixture.query() + "/3.json");
        Files.write(future, codec.query(new QueryAssets.Revision(
                fixture.query(), 3, current.savedAt(), current.content(), current.validation())));
        String orphan = UUID.randomUUID().toString();
        Path orphanFile = fixture.state().resolve(".workbench/query-history/" + GRAPH + "/" + orphan + "/1.json");
        Files.createDirectories(orphanFile.getParent());
        Files.write(orphanFile, codec.query(new QueryAssets.Revision(
                orphan, 1, current.savedAt(), current.content(), current.validation())));
        mapping(fixture.state(), ".history/orphan/7.json", 7);
        var report = MetadataSnapshots.retention(bundle(fixture.state()), ONE);
        for (String key : List.of(
                ".history/" + GRAPH + "/2.json", ".history/orphan/7.json",
                ".workbench/query-history/" + GRAPH + "/" + fixture.query() + "/3.json",
                ".workbench/query-history/" + GRAPH + "/" + orphan + "/1.json")) {
            assertEquals(KEEP, document(report, key).decision());
            assertTrue(document(report, key).reasons().contains(UNCOMMITTED_RECOVERY));
            assertFalse(document(report, key).outsidePolicy());
        }
    }

    @Test
    void retention_draftModelAndReports_keepTheirHistoricalMappingReferences() throws Exception {
        Path state = root.resolve("state");
        mapping(state, GRAPH + ".json", 3);
        mapping(state, ".history/" + GRAPH + "/1.json", 1);
        mapping(state, ".history/" + GRAPH + "/2.json", 2);
        var workbench = new WorkbenchStore(state, json);
        var schema = MappingVersionsTest.schema("a");
        var editor = new WorkbenchDocuments.Editor(Map.of(), Map.of());
        workbench.draft(GRAPH, 0, new WorkbenchDocuments.Draft(1L, schema, editor));
        var model = workbench.capture(GRAPH, 1);
        var inspection = new DraftInspection.Report(true, "now", 0, List.of(), List.of());
        workbench.report("validation", GRAPH, model.id(), inspection);
        String publication = UUID.randomUUID().toString();
        workbench.prepare(GRAPH, publication, 1);
        var inventory = workbench.inventory(GRAPH, System.nanoTime() + 5_000_000_000L);
        var review = new PublicationReview.Report(publication, model.id(), 1, 1, 2, model.id(), "now",
                inventory.digest(), true, true, false, inspection, List.of(), List.of(), List.of(), List.of(), Map.of());
        workbench.saveReview(GRAPH, review, System.nanoTime() + 5_000_000_000L);
        var report = MetadataSnapshots.retention(bundle(state), ONE);
        var first = document(report, ".history/" + GRAPH + "/1.json");
        assertTrue(first.reasons().containsAll(
                List.of(DRAFT_BASE_VERSION, MODEL_BASE_VERSION, PUBLICATION_VERSION)));
        assertEquals(List.of(REPORT_REFERENCE), document(report, ".history/" + GRAPH + "/2.json").reasons());
        assertTrue(document(report, ".workbench/models/" + GRAPH + "/" + model.id() + ".json")
                .reasons().contains(REPORT_REFERENCE));
        assertEquals(0, report.reviewCandidates());
    }

    @Test
    void retention_missingOptionalBaseReference_isReportedWithoutPretendingItExists() throws Exception {
        Path state = root.resolve("state");
        var workbench = new WorkbenchStore(state, json);
        workbench.draft(GRAPH, 0, new WorkbenchDocuments.Draft(999L, MappingVersionsTest.schema("a"),
                new WorkbenchDocuments.Editor(Map.of(), Map.of())));
        var report = MetadataSnapshots.retention(bundle(state), ONE);
        assertFalse(report.knownReferencesPresent());
        assertEquals(List.of(new MetadataRetention.MissingReference(
                        ".workbench/drafts/" + GRAPH + ".json", ".history/" + GRAPH + "/999.json", DRAFT_BASE_VERSION)),
                report.missingReferences());
        assertFalse(report.deletionSupported());
    }

    @Test
    void retention_invalidPolicyTamperingAndIncompatibleManifest_rejectBeforeReporting() throws Exception {
        for (int value : new int[]{-1, 0, 10001}) {
            assertThrows(IllegalArgumentException.class, () -> new MetadataRetention.Policy(value, 1));
            assertThrows(IllegalArgumentException.class, () -> new MetadataRetention.Policy(1, value));
        }
        assertNotNull(new MetadataRetention.Policy(10000, 10000));
        assertThrows(NullPointerException.class, () -> MetadataSnapshots.retention(root.resolve("missing"), null));
        Path state = root.resolve("state");
        mapping(state, GRAPH + ".json", 1);
        Path bundle = bundle(state);
        Path mapping = bundle.resolve("data/" + GRAPH + ".json");
        byte[] saved = Files.readAllBytes(mapping);
        Files.writeString(mapping, "{}");
        assertThrows(IOException.class, () -> MetadataSnapshots.retention(bundle, ONE));
        Files.write(mapping, saved);
        Path manifest = bundle.resolve("manifest.json");
        var value = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(manifest.toFile());
        value.put("metadataVersion", 999);
        Files.write(manifest, json.writeValueAsBytes(value));
        assertThrows(IOException.class, () -> MetadataSnapshots.retention(bundle, ONE));
    }

    @Test
    void retention_manifestMatchesButBusinessChecksumIsBroken_stillRejectsAssessment() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        Path bundle = bundle(fixture.state());
        Path query = bundle.resolve("data/.workbench/queries/" + GRAPH + "/" + fixture.query() + ".json");
        var saved = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(query.toFile());
        saved.put("checksum", "0".repeat(64));
        Files.write(query, json.writeValueAsBytes(saved));
        // 模拟外层摘要一致、内部业务记录损坏：不能仅凭manifest通过就生成候选。
        Path manifestFile = bundle.resolve("manifest.json");
        var manifest = json.readValue(manifestFile.toFile(), MetadataSnapshots.Manifest.class);
        var entries = new java.util.ArrayList<MetadataSnapshots.Entry>();
        long bytes = 0;
        for (var entry : manifest.entries()) {
            byte[] content = Files.readAllBytes(bundle.resolve("data").resolve(entry.key()));
            bytes += content.length;
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
            entries.add(new MetadataSnapshots.Entry(entry.key(), entry.graph(), content.length, digest));
        }
        String digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(entries)));
        Files.write(manifestFile, json.writeValueAsBytes(new MetadataSnapshots.Manifest(
                manifest.format(), manifest.metadataVersion(), manifest.createdAt(), bytes, digest, entries)));
        assertThrows(IOException.class, () -> MetadataSnapshots.retention(bundle, ONE));
    }

    @Test
    void main_retentionPlan_returnsStructuredReadOnlyJsonWithoutQueryContent() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        Path bundle = bundle(fixture.state());
        var original = System.out;
        var output = new ByteArrayOutputStream();
        try (var capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            try {
                System.setOut(capture);
                MetadataMigration.main(new String[]{"retention-plan", bundle.toString(), "1", "1"});
            } finally {
                System.setOut(original);
            }
        }
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.startsWith("METADATA_MIGRATION "));
        var report = json.readTree(text.substring("METADATA_MIGRATION ".length()));
        assertFalse(report.get("deletionSupported").booleanValue());
        assertTrue(report.get("knownReferencesPresent").booleanValue());
        assertEquals(1, report.get("policy").get("keepMappingVersions").intValue());
        assertEquals(MetadataSnapshots.inspect(bundle).documents(), report.get("items").size());
        assertFalse(text.contains("MATCH ("));
        assertFalse(text.contains("中文历史"));
        assertThrows(IllegalArgumentException.class,
                () -> MetadataMigration.main(new String[]{"retention-plan", bundle.toString(), "1"}));
    }
}
