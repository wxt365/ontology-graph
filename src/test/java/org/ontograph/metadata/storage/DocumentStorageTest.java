package org.ontograph.metadata.storage;

import java.nio.file.*;
import java.io.IOException;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 相同文档键、预算和分页合同必须实际落到FILE或JDBC，不能由业务代码选择物理路径。
 */
class DocumentStorageTest {
    @TempDir
    Path root;
    private static final String ID = "00000000-0000-0000-0000-000000000001";

    @Test
    void key_namespaceAndOwnership_rejectHostPathsAndTraversal() {
        var key = DocumentKey.ROOT.child(".workbench").child("query-history/modern").child(ID).child("1.json");
        assertEquals("modern", key.graph());
        assertEquals("1.json", key.name());
        assertEquals(ID, key.parent().name());
        assertEquals(DocumentKey.ROOT, new DocumentKey("modern.json").parent());
        assertEquals("modern", new DocumentKey(".history/modern/1.json").graph());
        for (String invalid : Arrays.asList(null, "/absolute", "../a", "a/../b", "a//b", "a/", "C:\\state", "a\\b", "x".repeat(513)))
            assertThrows(IllegalArgumentException.class, () -> new DocumentKey(invalid));
        assertThrows(IllegalArgumentException.class, DocumentKey.ROOT::graph);
        assertThrows(IllegalArgumentException.class, () -> DocumentKey.ROOT.child(""));
    }

    @Test
    void file_bytesBatchAndBounds_preserveOpaqueContentAndSelectionOrder() throws Exception {
        var documents = new MetadataDocuments(root, (MetadataDatabase) null);
        var folder = new DocumentKey(".history/modern");
        documents.createDirectories(folder);
        var first = folder.child("1.json");
        var second = folder.child("2.json");
        var absent = folder.child("3.json");
        byte[] value = new byte[]{0, 1, (byte) 255};
        documents.write(first, value);
        documents.write(second, new byte[]{2});
        assertArrayEquals(value, documents.read(first, 3));
        assertThrows(IOException.class, () -> documents.read(first, 2));
        var batch = documents.readBatch(List.of(second, absent, first, second), 3);
        assertEquals(List.of(second, first), List.copyOf(batch.keySet()));
        assertThrows(UnsupportedOperationException.class, batch::clear);
        assertNull(documents.read(absent, 10));
        assertThrows(IllegalArgumentException.class, () -> documents.read(DocumentKey.ROOT, 10));
        assertThrows(IllegalArgumentException.class, () -> documents.read(root.resolve("../outside.json"), 10));
        assertFalse(documents.shared());
    }

    private void write(MetadataDocuments documents, String name) throws Exception {
        var key = new DocumentKey(name);
        documents.createDirectories(key.parent());
        documents.write(key, new byte[]{1});
    }

    @Test
    void file_graphAndUuidPages_preserveNameOrderAndExcludeEmptyOrQueryOnlyGraphs() throws Exception {
        var documents = new MetadataDocuments(root, (MetadataDatabase) null);
        for (String name : List.of("a.json", "a-b.json", "a0.json", ".workbench/drafts/draft.json",
                ".workbench/dashboards/legacy.json", ".workbench/boards/named/" + ID + ".json", ".workbench/queries/hidden/" + ID + ".json"))
            write(documents, name);
        documents.createDirectories(new DocumentKey(".workbench/boards/empty"));
        assertEquals(List.of("a", "a-b", "a0"), documents.graphNames(DocumentStorage.GraphListing.PUBLISHED, null, 100));
        assertEquals(List.of("a-b"), documents.graphNames(DocumentStorage.GraphListing.PUBLISHED, "a", 1));
        assertEquals(List.of("draft", "legacy", "named"), documents.graphNames(DocumentStorage.GraphListing.WORKBENCH, null, 100));
        assertEquals(List.of("legacy", "named"), documents.graphNames(DocumentStorage.GraphListing.BOARD_OWNERS, null, 100));
        var folder = new DocumentKey(".workbench/boards/named");
        assertEquals(List.of(ID), documents.uuidNames(folder, null, 1));
        assertTrue(documents.uuidNames(folder, ID, 1).isEmpty());
        try (var entries = documents.entries(folder, true)) {
            var iterator = entries.iterator();
            assertTrue(iterator.hasNext());
            entries.close();
            assertFalse(iterator.hasNext());
            assertThrows(IllegalStateException.class, entries::iterator);
        }
    }

    @Test
    void port_invalidBatch_isRejectedBeforeAnyBackendCall() throws Exception {
        var backend = mock(DocumentStorage.class);
        var documents = MetadataDocuments.using(root, backend);
        var key = new DocumentKey("modern.json");
        assertThrows(IllegalArgumentException.class, () -> documents.readBatch(Collections.nCopies(129, key), 1));
        assertThrows(IllegalArgumentException.class, () -> documents.readBatch(List.of(key, key), 8 * 1024 * 1024));
        assertThrows(IllegalArgumentException.class, () -> documents.read(key, 0));
        verifyNoInteractions(backend);
    }
}
