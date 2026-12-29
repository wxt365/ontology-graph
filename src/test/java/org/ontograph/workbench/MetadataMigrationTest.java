package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.*;
import org.ontograph.metadata.storage.*;

import static org.junit.jupiter.api.Assertions.*;

class MetadataMigrationTest {
    @TempDir
    Path root;
    static final String GRAPH = "migration", TOKEN = "c16dd63d-b26c-4fab-b817-e93ebc24cb71";

    record Fixture(Path state, String query, String publication, String prepared) {
    }

    static Fixture fixture(Path state) throws Exception {
        var json = new ObjectMapper();
        var mappings = new MappingStore(state, json);
        var workbench = new WorkbenchStore(state, json);
        var schema = MappingVersionsTest.schema("a");
        var draft = new WorkbenchDocuments.Draft(0L, schema, new WorkbenchDocuments.Editor(Map.of(), Map.of()));
        workbench.draft(GRAPH, 0, draft);
        String publication = UUID.randomUUID().toString();
        var intent = workbench.prepare(GRAPH, publication, 1);
        mappings.publishModel(GRAPH, schema, intent.publication(), MappingVersionsTest.metadata());
        String query = UUID.randomUUID().toString();
        var validation = new QueryAssets.Validation(1, schema, Map.of());
        for (int i = 0; i < 2; i++)
            workbench.query(GRAPH, query, i, new QueryAssets.Content("中文历史" + i, "", "MATCH (n:V) RETURN n", Map.of()), validation);
        var card = new WorkbenchDocuments.Card("fixed", "固定旧修订", GRAPH, null, "{}", "table", 12, 320, query, 1L, null, null);
        workbench.board("foreign", "default", 0, new WorkbenchDocuments.Dashboard("跨图", List.of(card)));
        workbench.draft(GRAPH, 1, new WorkbenchDocuments.Draft(1L, schema, draft.editor()));
        String prepared = UUID.randomUUID().toString();
        workbench.prepare(GRAPH, prepared, 2);
        // 模拟历史预写后、当前指针提交前中断。导入后仍须隐藏。
        Files.write(state.resolve(".history/" + GRAPH + "/2.json"), json.writeValueAsBytes(new MappingStore.Published(2, schema)));
        return new Fixture(state, query, publication, prepared);
    }

    static void assertRestored(Path state, Fixture fixture) throws Exception {
        var mappings = new MappingStore(state, new ObjectMapper());
        var wb = new WorkbenchStore(state, new ObjectMapper());
        assertEquals(1, mappings.current(GRAPH).version());
        assertEquals(List.of(1L), mappings.versions(GRAPH, null, 100).versions());
        assertEquals(1, mappings.publication(GRAPH, fixture.publication()).version());
        assertNotNull(wb.intent(GRAPH, fixture.prepared()));
        assertNull(mappings.publication(GRAPH, fixture.prepared()));
        assertEquals(2, wb.query(GRAPH, fixture.query()).revision());
        assertEquals("中文历史0", wb.query(GRAPH, fixture.query(), 1).content().name());
        assertEquals(1, wb.board("foreign", "default").content().cards().getFirst().queryRevision());
        assertEquals(2, wb.draft(GRAPH).revision());
    }

    @Test
    void fileRoundTrip_preservesIdsPointersHistoryAndFrozenTarget() throws Exception {
        var f = fixture(root.resolve("source"));
        Path bundle = root.resolve("bundle"), target = root.resolve("restored");
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.exportFile(f.state(), bundle, TOKEN));
        MetadataMaintenance.freezeFile(f.state(), TOKEN);
        var report = MetadataSnapshots.exportFile(f.state(), bundle, TOKEN);
        assertEquals(report, MetadataSnapshots.inspect(bundle));
        var approval = new MetadataSnapshots.ImportApproval(report.digest(), Set.of(SourceRef.CAPABILITY));
        assertEquals(report, MetadataSnapshots.importFile(bundle, target, TOKEN, approval));
        assertEquals(report, MetadataSnapshots.importFile(bundle, target, TOKEN, approval));
        assertRestored(target, f);
        assertTrue(MetadataMaintenance.fileStatus(target).frozen());
        var wb = new WorkbenchStore(target, new ObjectMapper());
        assertEquals(MetadataFailure.Reason.STORE_FROZEN, assertThrows(MetadataFailure.class, () -> wb.draft(GRAPH, 2, wb.draft(GRAPH).content())).reason());
        assertThrows(IllegalStateException.class, () -> MetadataMaintenance.thawFile(target, UUID.randomUUID().toString()));
        MetadataMaintenance.thawFile(target, TOKEN);
        assertEquals(3, wb.draft(GRAPH, 2, wb.draft(GRAPH).content()).revision());
    }

    @Test
    void fileFreeze_waitsForWriterAndCannotRaceItsCommit() throws Exception {
        Path state = Files.createDirectory(root.resolve("state"));
        var process = new java.util.concurrent.locks.ReentrantLock();
        try (var permit = MetadataFileLock.acquire(process, state.resolve(".metadata.lock"), null, () -> new MetadataFailure(MetadataFailure.Reason.STORE_BUSY, "busy")); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var freeze = executor.submit(() -> assertThrows(MetadataFailure.class, () -> MetadataMaintenance.freezeFile(state, TOKEN)));
            assertEquals(MetadataFailure.Reason.STORE_BUSY, freeze.get(2, TimeUnit.SECONDS).reason());
        }
        assertTrue(MetadataMaintenance.freezeFile(state, TOKEN).frozen());
        assertEquals(MetadataFailure.Reason.STORE_FROZEN, assertThrows(MetadataFailure.class, () -> MetadataFileLock.acquire(process, state.resolve(".metadata.lock"), null, () -> null)).reason());
    }

    @Test
    void export_corruptReferenceOrUnknownFieldStopsBeforeCreatingBundle() throws Exception {
        var f = fixture(root.resolve("source"));
        MetadataMaintenance.freezeFile(f.state(), TOKEN);
        Files.delete(f.state().resolve(".workbench/query-history/" + GRAPH + "/" + f.query() + "/1.json"));
        assertThrows(IOException.class, () -> MetadataSnapshots.exportFile(f.state(), root.resolve("bundle"), TOKEN));
        assertFalse(Files.exists(root.resolve("bundle")));
    }

    @Test
    void import_tamperSymlinkAndConflictingDestinationAreRejected() throws Exception {
        var f = fixture(root.resolve("source"));
        MetadataMaintenance.freezeFile(f.state(), TOKEN);
        Path bundle = root.resolve("bundle");
        MetadataSnapshots.exportFile(f.state(), bundle, TOKEN);
        Path existing = Files.createDirectory(root.resolve("existing"));
        Files.writeString(existing.resolve("foreign.json"), "{}");
        assertThrows(IllegalStateException.class, () -> MetadataSnapshots.importFile(bundle, existing, TOKEN,
                new MetadataSnapshots.ImportApproval(MetadataSnapshots.inspect(bundle).digest(), Set.of(SourceRef.CAPABILITY))));
        Path mapping = bundle.resolve("data/" + GRAPH + ".json");
        byte[] bytes = Files.readAllBytes(mapping);
        Files.writeString(mapping, "{}");
        assertThrows(IOException.class, () -> MetadataSnapshots.inspect(bundle));
        Files.delete(mapping);
        Files.createSymbolicLink(mapping, f.state().resolve(GRAPH + ".json"));
        assertThrows(IOException.class, () -> MetadataSnapshots.inspect(bundle));
        Files.delete(mapping);
        Files.write(mapping, bytes);
        assertNotNull(MetadataSnapshots.inspect(bundle));
    }

    @Test
    void export_committedPublicationCannotLoseIndexAndUnknownFieldsCannotBeDropped() throws Exception {
        var f = fixture(root.resolve("source"));
        MetadataMaintenance.freezeFile(f.state(), TOKEN);
        Path index = f.state().resolve(".publications/" + GRAPH + "/" + f.publication() + ".json");
        byte[] saved = Files.readAllBytes(index);
        Files.delete(index);
        assertThrows(IOException.class, () -> MetadataSnapshots.exportFile(f.state(), root.resolve("missing-index"), TOKEN));
        Files.write(index, saved);
        Path draft = f.state().resolve(".workbench/drafts/" + GRAPH + ".json");
        var value = new ObjectMapper().readTree(draft.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) value).put("futureUnsupportedField", true);
        Files.writeString(draft, value.toString());
        assertThrows(IOException.class, () -> MetadataSnapshots.exportFile(f.state(), root.resolve("unknown-field"), TOKEN));
    }
}
