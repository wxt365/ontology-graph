package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DashboardBindingsTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    static final String QUERY = "00000000-0000-4000-8000-000000000001", BOARD = "00000000-0000-4000-8000-000000000002";

    WorkbenchDocuments.Card card(String id) {
        return new WorkbenchDocuments.Card(id, id, "example", null, "{}", "text", 6, 160, QUERY, 1L, null, null);
    }

    Schema schema(String table) {
        return Schema.validate(new Schema(Map.of("P", GraphFixtures.mapping(table, "id", null, null, null, null, Map.of("name", "name"))), Map.of()));
    }

    QueryAssets.Content query(String name, String cypher) {
        return new QueryAssets.Content(name, null, cypher, Map.of());
    }

    @Test
    void document_boundCardRequiresExactReferenceAndRejectsConflictingFields() {
        var valid = card("a");
        WorkbenchDocuments.validate(new WorkbenchDocuments.Dashboard("看板", List.of(valid)), json);
        for (var bad : List.of(new WorkbenchDocuments.Card("a", "a", "example", "MATCH (n) RETURN n", "{}", "text", 6, 160, QUERY, 1L, null, null),
                new WorkbenchDocuments.Card("a", "a", "example", null, "{}", "text", 6, 160, QUERY, null, null, null),
                new WorkbenchDocuments.Card("a", "a", "example", null, "{}", "text", 6, 160, QUERY, 1L, 1L, null)))
            assertThrows(IllegalArgumentException.class, () -> WorkbenchDocuments.validate(new WorkbenchDocuments.Dashboard("看板", List.of(bad)), json));
    }

    @Test
    void storage_multipleBoardsKeepLegacyAliasIndependentCasPaginationAndRestart() throws Exception {
        var store = new WorkbenchStore(state, json);
        var empty = new WorkbenchDocuments.Dashboard("默认", List.of());
        store.dashboard("example", 0, empty);
        store.board("example", BOARD, 0, new WorkbenchDocuments.Dashboard("第二个", List.of()));
        assertEquals("默认", store.board("example", "default").content().title());
        assertEquals(1, store.board("example", BOARD).revision());
        assertThrows(MetadataFailure.class, () -> store.board("example", BOARD, 0, empty));
        var page = store.boards("example", null, 1);
        assertEquals(BOARD, page.items().getFirst().id());
        assertEquals(BOARD, page.nextAfter());
        assertEquals("default", store.boards("example", page.nextAfter(), 1).items().getFirst().id());
        var restarted = new WorkbenchStore(state, json);
        assertEquals(1, restarted.dashboard("example").revision());
        restarted.board("example", BOARD, 1, empty);
        assertEquals(1, restarted.dashboard("example").revision());
        store.board("only-board", BOARD, 0, empty);
        assertTrue(store.names(null, 20).contains("only-board"));
        Files.writeString(state.resolve(".workbench/boards/example/" + BOARD + ".json"), "{}");
        assertThrows(java.io.IOException.class, () -> restarted.board("example", BOARD));
        assertThrows(IllegalArgumentException.class, () -> store.board("example", "../bad"));
    }

    @Test
    void service_confirmationIsPerCardAndVersion_trialDoesNotAdoptAndCasProtectsUpgrade() throws Exception {
        var old = schema("source");
        var changed = schema("other");
        var before = new QueryAssets.Validation(1, old, Map.of());
        var current = new QueryAssets.Validation(2, changed, Map.of());
        var store = new WorkbenchStore(state, json);
        store.query("example", QUERY, 0, query("旧", "MATCH (n:P) RETURN count(n)"), before);
        var graphs = mock(GraphService.class);
        var published = new GraphService.PublishedSchema(2, changed, "example");
        when(graphs.schema("example")).thenReturn(Optional.of(published));
        when(graphs.validateAsset(any(), any(), anyMap())).thenReturn(current);
        when(graphs.query(any(), anyString(), anyMap())).thenReturn(new GraphService.Result(2, List.of("count"), List.of(List.of(1)), false));
        var service = new WorkbenchService(state, json, graphs);
        service.board("example", BOARD, 0, new WorkbenchDocuments.Dashboard("看板", List.of(card("a"), card("b"))));
        assertFalse(service.inspectCard("example", BOARD, "a", null).executable());
        assertThrows(QueryAssets.ReviewRequired.class, () -> service.executeCard("example", BOARD, "a", 1, null));
        verify(graphs, never()).query(any(), anyString(), anyMap());
        String digest = store.bindingDigest(current);
        var confirmed = service.confirmCard("example", BOARD, "a", 1, 2, digest, null);
        assertEquals(2, confirmed.revision());
        assertTrue(service.inspectCard("example", BOARD, "a", null).confirmed());
        assertFalse(service.inspectCard("example", BOARD, "b", null).confirmed());
        assertEquals(2, service.executeCard("example", BOARD, "a", 2, null).version());
        var fake = new WorkbenchDocuments.Card("b", "b", "example", null, "{}", "text", 6, 160, QUERY, 1L, 2L, digest);
        assertThrows(IllegalArgumentException.class, () -> service.board("example", BOARD, 2, new WorkbenchDocuments.Dashboard("伪造", List.of(fake))));
        store.query("example", QUERY, 1, query("新", "MATCH (n:P) RETURN n.name"), current);
        assertEquals(1, service.board("example", BOARD).content().cards().getFirst().queryRevision());
        var candidate = service.previewUpgrade("example", BOARD, "a", 2, 2, null);
        assertEquals(2, candidate.candidate().revision());
        service.trialUpgrade("example", BOARD, "a", 2, 2, 2, null, digest);
        assertEquals(1, service.board("example", BOARD).content().cards().getFirst().queryRevision());
        var adopted = service.adoptUpgrade("example", BOARD, "a", 2, 2, 2, null, digest);
        assertEquals(3, adopted.revision());
        assertEquals(2, adopted.content().cards().getFirst().queryRevision());
        assertEquals(1, adopted.content().cards().getLast().queryRevision());
        assertThrows(MetadataFailure.class, () -> service.adoptUpgrade("example", BOARD, "a", 2, 2, 2, null, digest));
        when(graphs.schema("example")).thenReturn(Optional.of(new GraphService.PublishedSchema(3, changed, "example")));
        when(graphs.validateAsset(any(), any(), anyMap())).thenReturn(new QueryAssets.Validation(3, changed, Map.of()));
        assertThrows(QueryAssets.ReviewRequired.class, () -> service.executeCard("example", BOARD, "b", 3, null));
        assertThrows(MetadataFailure.class, () -> service.confirmCard("example", BOARD, "b", 3, 3, digest, null));
    }
}
