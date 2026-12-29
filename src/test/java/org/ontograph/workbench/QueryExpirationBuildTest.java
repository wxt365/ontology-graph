package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计划与产物都使用独立临时路径，不对运行目录执行到期。
 */
class QueryExpirationBuildTest {
    @TempDir
    Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchCodec codec = new WorkbenchCodec(json);
    private static final String GRAPH = "example", ID = QueryAssetsTest.ID;
    private static final String TOKEN = "00000000-0000-4000-8000-000000000002";
    private static final String RETENTION = "00000000-0000-4000-8000-000000000003";
    private static final String TIME = "2026-12-13T00:00:00Z";

    private record Fixture(Path state, Path bundle, WorkbenchStore store) {
    }

    private WorkbenchDocuments.Card card(long revision) {
        return new WorkbenchDocuments.Card("pin", "固定修订", GRAPH, null, "{}", "table", 12, 320,
                ID, revision, null, null);
    }

    private Fixture fixture() throws Exception {
        Path state = root.resolve("state");
        var store = new WorkbenchStore(state, json);
        var schema = MappingVersionsTest.schema("a");
        new MappingStore(state, json).publish(GRAPH, schema, MappingVersionsTest.metadata());
        for (int revision = 0; revision < 6; revision++) {
            store.query(GRAPH, ID, revision, new QueryAssets.Content(
                            "查询" + revision, null, "MATCH (n:V) RETURN n.a", Map.of()),
                    new QueryAssets.Validation(1, schema, Map.of()));
        }
        store.board("foreign", "default", 0, new WorkbenchDocuments.Dashboard("跨图旧看板", List.of(card(1))));
        store.board("foreign", RETENTION, 0, new WorkbenchDocuments.Dashboard("跨图多看板", List.of(card(3))));
        MetadataMaintenance.freezeFile(state, TOKEN);
        Path bundle = root.resolve("source");
        MetadataSnapshots.exportFile(state, bundle, TOKEN);
        return new Fixture(state, bundle, store);
    }

    private QueryHistoryMaintenance.Plan plan(Fixture fixture) throws Exception {
        return MetadataSnapshots.expirationPlan(fixture.bundle(), root.resolve("plan.json"), 2, RETENTION, TIME);
    }

    private Map<String, String> hashes(Path directory) throws Exception {
        var result = new TreeMap<String, String>();
        try (var files = Files.walk(directory)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                result.put(directory.relativize(file).toString(),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                .digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    @Test
    void build_retainsCrossGraphPinsAndRecentRevisions_andPreservesAllSourceBytes() throws Exception {
        var fixture = fixture();
        var before = hashes(fixture.bundle());
        var stateBefore = hashes(fixture.state());
        var plan = plan(fixture);
        assertEquals(List.of(2L, 4L), plan.specification().replacements().stream()
                .map(QueryHistoryMaintenance.Replacement::revision).toList());
        assertEquals(2, plan.specification().protectedByCards());
        Path target = root.resolve("result");
        var result = MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"), target, plan.digest());
        assertFalse(result.reused());
        assertEquals(plan.digest(), result.planDigest());
        assertEquals(result.snapshot(), MetadataSnapshots.inspect(target));
        Path restored = root.resolve("restored");
        MetadataSnapshots.importFile(target, restored, TOKEN, new MetadataSnapshots.ImportApproval(
                result.snapshot().digest(), java.util.Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        var store = new WorkbenchStore(restored, json);
        for (long revision : List.of(1L, 3L, 5L, 6L)) {
            assertEquals(revision, store.query(GRAPH, ID, revision).revision());
        }
        for (long revision : List.of(2L, 4L)) {
            assertThrows(QueryAssets.RevisionExpired.class, () -> store.query(GRAPH, ID, revision));
        }
        assertEquals(List.of(6L, 5L, 3L, 1L), store.queryHistory(GRAPH, ID, null, 20).items().stream()
                .map(QueryAssets.Summary::revision).toList());
        assertEquals(before, hashes(fixture.bundle()));
        assertEquals(stateBefore, hashes(fixture.state()));
    }

    @Test
    void plan_andCompletedBuild_recoverByExactContentWithoutRewritingOutput() throws Exception {
        var fixture = fixture();
        var plan = plan(fixture);
        byte[] encoded = Files.readAllBytes(root.resolve("plan.json"));
        assertEquals(plan, plan(fixture));
        assertArrayEquals(encoded, Files.readAllBytes(root.resolve("plan.json")));
        var first = MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"),
                root.resolve("result"), plan.digest());
        var before = hashes(root.resolve("result"));
        var retry = MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"),
                root.resolve("result"), plan.digest());
        assertTrue(retry.reused());
        assertEquals(first.snapshot(), retry.snapshot());
        assertEquals(before, hashes(root.resolve("result")));
        assertThrows(IOException.class, () -> MetadataSnapshots.expirationPlan(
                fixture.bundle(), root.resolve("plan.json"), 1, RETENTION, TIME));
        assertArrayEquals(encoded, Files.readAllBytes(root.resolve("plan.json")));
    }

    @Test
    void build_wrongApprovalOrForgedPlan_isRejectedBeforeCreatingTarget() throws Exception {
        var fixture = fixture();
        var approved = plan(fixture);
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                fixture.bundle(), root.resolve("plan.json"), root.resolve("wrong"), "0".repeat(64)));
        assertFalse(Files.exists(root.resolve("wrong")));
        var original = approved.specification();
        var replacements = new ArrayList<>(original.replacements());
        replacements.removeFirst(); // 重新计算外层摘要也不能改变重算出的完整计划。
        var forged = new QueryHistoryMaintenance.Specification(1, original.requiredReader(), original.sourceDigest(),
                original.keepLatest(), original.retentionId(), original.expiredAt(),
                original.protectedByCards(), replacements);
        var plan = new QueryHistoryMaintenance.Plan(codec.digest(forged), forged);
        Files.write(root.resolve("forged.json"), json.writeValueAsBytes(plan));
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                fixture.bundle(), root.resolve("forged.json"), root.resolve("forged-result"), plan.digest()));
        assertFalse(Files.exists(root.resolve("forged-result")));
    }

    @Test
    void build_newForeignPinMakesPriorPlanStale() throws Exception {
        var fixture = fixture();
        var approved = plan(fixture);
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        fixture.store().board("new-foreign", "default", 0,
                new WorkbenchDocuments.Dashboard("后来固定修订2", List.of(card(2))));
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        Path updated = root.resolve("updated");
        MetadataSnapshots.exportFile(fixture.state(), updated, TOKEN);
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                updated, root.resolve("plan.json"), root.resolve("result"), approved.digest()));
        assertFalse(Files.exists(root.resolve("result")));
        var fresh = MetadataSnapshots.expirationPlan(updated, root.resolve("fresh.json"), 2, RETENTION, TIME);
        assertEquals(List.of(4L), fresh.specification().replacements().stream()
                .map(QueryHistoryMaintenance.Replacement::revision).toList());
    }

    @Test
    void build_existingDifferentTarget_isNotOverwritten() throws Exception {
        var fixture = fixture();
        var approved = plan(fixture);
        Path target = root.resolve("existing");
        MetadataSnapshots.exportFile(fixture.state(), target, TOKEN);
        var before = hashes(target);
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                fixture.bundle(), root.resolve("plan.json"), target, approved.digest()));
        assertEquals(before, hashes(target));
    }

    private record LegacyManifest(int format, int metadataVersion, String createdAt,
                                  long totalBytes, String digest, List<MetadataSnapshots.Entry> entries) {
    }

    @Test
    void bundle_requiredReaderGatesOldTools_andRejectsUnknownOrMissingCapabilities() throws Exception {
        var fixture = fixture();
        var approved = plan(fixture);
        var strict = Schema.strictMapper(new ObjectMapper());
        assertThrows(IOException.class, () -> strict.readValue(
                fixture.bundle().resolve("manifest.json").toFile(), LegacyManifest.class));
        Path target = root.resolve("result");
        MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"), target, approved.digest());
        Path file = target.resolve("manifest.json");
        var manifest = json.readValue(file.toFile(), MetadataSnapshots.Manifest.class);
        assertEquals(2, manifest.format());
        assertEquals(List.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY), manifest.requiredCapabilities());
        assertThrows(IOException.class, () -> strict.readValue(file.toFile(), LegacyManifest.class));
        for (List<String> capabilities : List.of(List.of("unknown-reader"), List.<String>of())) {
            ObjectNode node = (ObjectNode) json.valueToTree(manifest);
            node.set("requiredCapabilities", json.valueToTree(capabilities));
            Files.write(file, json.writeValueAsBytes(node));
            assertThrows(IOException.class, () -> MetadataSnapshots.inspect(target));
        }
    }

    @Test
    void plan_outputAliasesSymlinksAndInvalidParameters_areRejected() throws Exception {
        var fixture = fixture();
        assertThrows(IOException.class, () -> MetadataSnapshots.expirationPlan(
                fixture.bundle(), fixture.bundle().resolve("plan.json"), 2, RETENTION, TIME));
        var approved = plan(fixture);
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                fixture.bundle(), root.resolve("plan.json"), fixture.bundle(), approved.digest()));
        Path link = root.resolve("link.json");
        Files.createSymbolicLink(link, root.resolve("plan.json"));
        assertThrows(IOException.class, () -> MetadataSnapshots.expirationPlan(
                fixture.bundle(), link, 2, RETENTION, TIME));
        assertThrows(IOException.class, () -> MetadataSnapshots.expire(
                fixture.bundle(), link, root.resolve("result"), approved.digest()));
        assertThrows(IllegalArgumentException.class, () -> MetadataSnapshots.expirationPlan(
                fixture.bundle(), root.resolve("bad.json"), 0, RETENTION, TIME));
        assertFalse(Files.exists(root.resolve("bad.json")));
    }

    @Test
    void plan_preservesFutureOrphanAndExistingExpirationRecords() throws Exception {
        var fixture = fixture();
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        var current = fixture.store().query(GRAPH, ID);
        Path folder = fixture.state().resolve(".workbench/query-history/" + GRAPH + "/" + ID);
        Files.write(folder.resolve("7.json"), codec.query(new QueryAssets.Revision(
                ID, 7, current.savedAt(), current.content(), current.validation())));
        String orphan = UUID.randomUUID().toString();
        Path orphanFile = folder.getParent().resolve(orphan).resolve("1.json");
        Files.createDirectories(orphanFile.getParent());
        Files.write(orphanFile, codec.query(new QueryAssets.Revision(
                orphan, 1, current.savedAt(), current.content(), current.validation())));
        var prior = fixture.store().query(GRAPH, ID, 2);
        byte[] receipt = codec.expiredQuery(new QueryHistoryRecord.Expiration(1, ID, 2, codec.digest(prior),
                TIME, TOKEN));
        Files.write(folder.resolve("2.json"), receipt);
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        Path source = root.resolve("with-receipt");
        MetadataSnapshots.exportFile(fixture.state(), source, TOKEN);
        assertThrows(IllegalArgumentException.class, () -> MetadataSnapshots.expirationPlan(
                source, root.resolve("reused-operation.json"), 2, TOKEN, TIME));
        assertFalse(Files.exists(root.resolve("reused-operation.json")));
        var approved = MetadataSnapshots.expirationPlan(source, root.resolve("plan.json"), 2, RETENTION, TIME);
        assertEquals(List.of(4L), approved.specification().replacements().stream()
                .map(QueryHistoryMaintenance.Replacement::revision).toList());
        MetadataSnapshots.expire(source, root.resolve("plan.json"), root.resolve("result"), approved.digest());
        assertArrayEquals(receipt, Files.readAllBytes(
                root.resolve("result/data/.workbench/query-history/example/" + ID + "/2.json")));
        assertTrue(Files.exists(root.resolve("result/data/.workbench/query-history/example/" + ID + "/7.json")));
        assertTrue(Files.exists(root.resolve("result/data/.workbench/query-history/example/" + orphan + "/1.json")));
    }

    @Test
    void build_outputLockContention_failsWithoutPublishingAndCanBeRetried() throws Exception {
        var fixture = fixture();
        var approved = plan(fixture);
        try (var lock = MetadataMaintenance.exclusive(root); var executor = Executors.newSingleThreadExecutor()) {
            var work = executor.submit(() -> assertThrows(MetadataFailure.class, () -> MetadataSnapshots.expire(
                    fixture.bundle(), root.resolve("plan.json"), root.resolve("result"), approved.digest())));
            assertEquals(MetadataFailure.Reason.STORE_BUSY, work.get(5, TimeUnit.SECONDS).reason());
            assertFalse(Files.exists(root.resolve("result")));
        }
        assertFalse(MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"),
                root.resolve("result"), approved.digest()).reused());
    }

    @Test
    void build_noEligibleHistory_keepsSnapshotContentUnchanged() throws Exception {
        var fixture = fixture();
        var approved = MetadataSnapshots.expirationPlan(fixture.bundle(), root.resolve("plan.json"),
                10000, RETENTION, TIME);
        assertTrue(approved.specification().replacements().isEmpty());
        var result = MetadataSnapshots.expire(fixture.bundle(), root.resolve("plan.json"),
                root.resolve("result"), approved.digest());
        assertEquals(MetadataSnapshots.inspect(fixture.bundle()), result.snapshot());
        assertEquals(2, json.readTree(root.resolve("result/manifest.json").toFile()).path("format").intValue());
    }

    @Test
    void plan_sameQueryUuidInAnotherGraph_doesNotConfusePinsOrHeads() throws Exception {
        var fixture = fixture();
        MetadataMaintenance.thawFile(fixture.state(), TOKEN);
        var schema = MappingVersionsTest.schema("a");
        new MappingStore(fixture.state(), json).publish("second", schema, MappingVersionsTest.metadata());
        for (int revision = 0; revision < 2; revision++) {
            fixture.store().query("second", ID, revision, new QueryAssets.Content(
                            "另一张图的查询", null, "MATCH (n:V) RETURN n.a", Map.of()),
                    new QueryAssets.Validation(1, schema, Map.of()));
        }
        fixture.store().board("second", "default", 0, new WorkbenchDocuments.Dashboard("第二张图", List.of(
                new WorkbenchDocuments.Card("pin", "另一个修订2", "second", null, "{}", "table", 12, 320,
                        ID, 2L, null, null))));
        MetadataMaintenance.freezeFile(fixture.state(), TOKEN);
        Path source = root.resolve("two-graphs");
        MetadataSnapshots.exportFile(fixture.state(), source, TOKEN);
        var approved = MetadataSnapshots.expirationPlan(source, root.resolve("plan.json"), 2, RETENTION, TIME);
        assertEquals(List.of(2L, 4L), approved.specification().replacements().stream()
                .map(QueryHistoryMaintenance.Replacement::revision).toList());
        assertTrue(approved.specification().replacements().stream().allMatch(value -> value.graph().equals(GRAPH)));
    }
}
