package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataRetention;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 在独立临时目录构造到期凭据，核对读取与迁移合同。
 */
class QueryHistoryExpirationTest {
    @TempDir
    Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchCodec codec = new WorkbenchCodec(json);
    private static final String ID = QueryAssetsTest.ID;
    private static final String GRAPH = "example";

    private QueryHistoryRecord.Expiration expiration(long revision) {
        return new QueryHistoryRecord.Expiration(1, ID, revision, "a".repeat(64),
                "2026-12-13T00:00:00Z", "00000000-0000-4000-8000-000000000002");
    }

    private Path history(Path state, long revision) {
        return state.resolve(".workbench/query-history/" + GRAPH + "/" + ID + "/" + revision + ".json");
    }

    private WorkbenchStore fixture(Path state) throws Exception {
        var store = new WorkbenchStore(state, json);
        var schema = MappingVersionsTest.schema("a");
        var mappings = new MappingStore(state, json);
        mappings.publish(GRAPH, schema, MappingVersionsTest.metadata());
        for (int revision = 0; revision < 3; revision++) {
            store.query(GRAPH, ID, revision, new QueryAssets.Content(
                            "查询" + revision, null, "MATCH (n:V) RETURN n.a", Map.of()),
                    new QueryAssets.Validation(1, schema, Map.of()));
        }
        return store;
    }

    private byte[] expired(WorkbenchStore store, long revision) throws Exception {
        var source = store.query(GRAPH, ID, revision);
        return codec.expiredQuery(new QueryHistoryRecord.Expiration(1, ID, revision, codec.digest(source),
                "2026-12-13T00:00:00Z", "00000000-0000-4000-8000-000000000002"));
    }

    @Test
    void codec_expirationKeepsIdentityAndChecksum_andCannotBeReadAsCurrentQuery() throws Exception {
        byte[] bytes = codec.expiredQuery(expiration(2));
        var record = codec.queryHistory(bytes, ID);
        assertNull(record.value());
        assertEquals(expiration(2), record.expired());
        assertThrows(QueryAssets.RevisionExpired.class, record::requireValue);
        assertThrows(IOException.class, () -> record.requireRevision(1));
        assertThrows(IOException.class, () -> codec.query(bytes, ID), "当前头不能被到期凭据替代");
        assertThrows(IOException.class, () -> codec.queryHistory(bytes, UUID.randomUUID().toString()));
    }

    @Test
    void codec_invalidFieldsChecksumsAndJson_areStorageErrors() throws Exception {
        for (String invalid : List.of("", "null", "[]", "{", "{} {}")) {
            assertThrows(IOException.class,
                    () -> codec.queryHistory(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8), ID));
        }
        ObjectNode valid = (ObjectNode) json.readTree(codec.expiredQuery(expiration(1)));
        for (String field : List.of("format", "id", "revision", "originalChecksum", "expiredAt", "retentionId")) {
            ObjectNode changed = valid.deepCopy();
            ((ObjectNode) changed.get("expired")).remove(field);
            assertThrows(IOException.class, () -> codec.queryHistory(json.writeValueAsBytes(changed), ID), field);
        }
        ObjectNode checksum = valid.deepCopy();
        checksum.put("checksum", "0".repeat(64));
        assertThrows(IOException.class, () -> codec.queryHistory(json.writeValueAsBytes(checksum), ID));
        ObjectNode unknown = valid.deepCopy();
        unknown.put("value", "不能夹带原查询");
        assertThrows(IOException.class, () -> codec.queryHistory(json.writeValueAsBytes(unknown), ID));
        ObjectNode oversized = valid.deepCopy();
        oversized.put("unknown", "x".repeat(16384));
        assertThrows(IOException.class, () -> codec.queryHistory(json.writeValueAsBytes(oversized), ID));
    }

    @Test
    void codec_unknownFormatAndInvalidDates_areRejectedEvenWithMatchingOuterChecksum() throws Exception {
        for (var value : List.of(
                new QueryHistoryRecord.Expiration(2, ID, 1, "a".repeat(64), "2026-12-13T00:00:00Z", ID),
                new QueryHistoryRecord.Expiration(1, ID, 1, "a".repeat(64), "not-an-instant", ID))) {
            byte[] bytes = json.writeValueAsBytes(Map.of("checksum", codec.digest(value), "expired", value));
            assertThrows(IOException.class, () -> codec.queryHistory(bytes, ID));
        }
    }

    @Test
    void query_oldPinnedRevisionRemainsAvailable_andExpiredRevisionNeverFallsBackOrExecutes() throws Exception {
        Path state = root.resolve("state");
        var store = fixture(state);
        Files.write(history(state, 2), expired(store, 2));
        var restarted = new WorkbenchStore(state, json);
        assertEquals(1, restarted.query(GRAPH, ID, 1).revision());
        assertThrows(QueryAssets.RevisionExpired.class, () -> restarted.query(GRAPH, ID, 2));
        assertNull(restarted.query(GRAPH, ID, 4));
        var graphs = mock(GraphService.class);
        var service = new QueryAssetService(restarted, graphs, QueryAssets.mapper(json));
        assertThrows(QueryAssets.RevisionExpired.class,
                () -> service.executeQuery(GRAPH, ID, 2, 1, "{}", null));
        assertThrows(QueryAssets.RevisionExpired.class,
                () -> service.inspectQuery(GRAPH, ID, 2, 1, "{}"));
        verifyNoInteractions(graphs);
        Files.delete(history(state, 1));
        assertThrows(IOException.class, () -> restarted.query(GRAPH, ID, 1));
    }

    @Test
    void migration_expiredSlotRoundTrip_preservesLivePinsAndExpirationEvidence() throws Exception {
        Path state = root.resolve("state");
        var store = fixture(state);
        Files.write(history(state, 2), expired(store, 2));
        store.board("foreign", "default", 0, new WorkbenchDocuments.Dashboard("固定旧修订", List.of(
                new WorkbenchDocuments.Card("a", "保留修订1", GRAPH, null, "{}", "table", 12, 320,
                        ID, 1L, null, null))));
        String token = UUID.randomUUID().toString();
        MetadataMaintenance.freezeFile(state, token);
        Path bundle = root.resolve("bundle");
        var exported = MetadataSnapshots.exportFile(state, bundle, token);
        assertEquals(exported, MetadataSnapshots.inspect(bundle));
        var report = MetadataSnapshots.retention(bundle, new MetadataRetention.Policy(1, 1));
        var entry = report.items().stream().filter(value -> value.key().endsWith("/" + ID + "/2.json"))
                .findFirst().orElseThrow();
        assertEquals(MetadataRetention.Kind.QUERY_EXPIRATION, entry.kind());
        assertTrue(entry.reasons().contains(MetadataRetention.Reason.EXPIRATION_EVIDENCE));
        Path restored = root.resolve("restored");
        MetadataSnapshots.importFile(bundle, restored, token, new MetadataSnapshots.ImportApproval(
                exported.digest(), java.util.Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        var next = new WorkbenchStore(restored, json);
        assertThrows(QueryAssets.RevisionExpired.class, () -> next.query(GRAPH, ID, 2));
        assertEquals(1, next.query(GRAPH, ID, 1).revision());
        assertEquals(List.of(3L, 1L), next.queryHistory(GRAPH, ID, null, 20).items().stream()
                .map(QueryAssets.Summary::revision).toList());
        MetadataMaintenance.thawFile(restored, token);
        assertEquals(4, next.query(GRAPH, ID, 3, next.query(GRAPH, ID).content(),
                next.query(GRAPH, ID).validation()).revision());
        assertThrows(QueryAssets.RevisionExpired.class, () -> next.query(GRAPH, ID, 2));
    }

    @Test
    void migration_pinnedExpiredRevisionOrFutureReceipt_rejectsInvalidSnapshot() throws Exception {
        Path state = root.resolve("state");
        var store = fixture(state);
        Files.write(history(state, 2), expired(store, 2));
        store.board("foreign", "default", 0, new WorkbenchDocuments.Dashboard("错误引用", List.of(
                new WorkbenchDocuments.Card("a", "不能到期固定修订", GRAPH, null, "{}", "table", 12, 320,
                        ID, 2L, null, null))));
        String token = UUID.randomUUID().toString();
        MetadataMaintenance.freezeFile(state, token);
        assertThrows(IOException.class, () -> MetadataSnapshots.exportFile(state, root.resolve("invalid"), token));
        MetadataMaintenance.thawFile(state, token);
        store.board("foreign", "default", 1, new WorkbenchDocuments.Dashboard("移除错误引用", List.of()));
        Files.write(history(state, 4), codec.expiredQuery(expiration(4)));
        MetadataMaintenance.freezeFile(state, token);
        assertThrows(IOException.class, () -> MetadataSnapshots.exportFile(state, root.resolve("future"), token));
    }

    @Test
    void retention_expirationEvidence_doesNotContinuePinningOriginalMapping() throws Exception {
        Path state = root.resolve("state");
        var store = new WorkbenchStore(state, json);
        var mappings = new MappingStore(state, json);
        var schema = MappingVersionsTest.schema("a");
        for (int revision = 1; revision <= 3; revision++) {
            mappings.publish(GRAPH, schema, MappingVersionsTest.metadata());
            store.query(GRAPH, ID, revision - 1, new QueryAssets.Content(
                            "查询" + revision, null, "MATCH (n:V) RETURN n.a", Map.of()),
                    new QueryAssets.Validation(revision, schema, Map.of()));
        }
        Files.write(history(state, 2), expired(store, 2));
        String token = UUID.randomUUID().toString();
        MetadataMaintenance.freezeFile(state, token);
        Path bundle = root.resolve("bundle");
        MetadataSnapshots.exportFile(state, bundle, token);
        var report = MetadataSnapshots.retention(bundle, new MetadataRetention.Policy(1, 1));
        var old = report.items().stream().filter(value -> value.key().equals(".history/example/2.json"))
                .findFirst().orElseThrow();
        assertEquals(MetadataRetention.Decision.REVIEW_CANDIDATE, old.decision());
        assertTrue(old.reasons().isEmpty());
    }
}
