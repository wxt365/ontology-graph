package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;

import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;

public class WorkbenchStoreTest {
    @TempDir
    Path state;
    private final ObjectMapper json = new ObjectMapper();

    static WorkbenchDocuments.Draft draft() {
        return new WorkbenchDocuments.Draft(0L, new Schema(Map.of("Person", GraphFixtures.mapping("", "", null, null, null, null, Map.of())), Map.of()), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
    }

    static WorkbenchDocuments.Dashboard board(String parameters) {
        return new WorkbenchDocuments.Dashboard("概览", List.of(new WorkbenchDocuments.Card("count", "数量", "alpha", "MATCH (n) RETURN count(*)", parameters, "text", 6, 160)));
    }

    @Test
    void save_incompleteDraftAndPreciseParameters_surviveReopenWithIndependentRevisions() throws Exception {
        var store = new WorkbenchStore(state, json);
        assertNull(store.draft("alpha"));
        assertNull(store.dashboard("alpha"));
        assertEquals(1, store.draft("alpha", 0, draft()).revision());
        assertEquals(1, store.dashboard("alpha", 0, board("{\"n\":170141183460469231731687303715884105727,\"d\":0.12345678901234567890123456789}")).revision());
        assertEquals(2, store.draft("alpha", 1, draft()).revision());
        var reopened = new WorkbenchStore(state, json);
        assertEquals(draft(), reopened.draft("alpha").content());
        assertTrue(reopened.dashboard("alpha").content().cards().getFirst().parameters().contains("170141183460469231731687303715884105727"));
        assertFalse(Files.exists(state.resolve("alpha.json")), "保存草稿不能发布映射");
    }

    @Test
    void save_largeList_remainsReadableAndKeepsTotalValueBudget() throws Exception {
        var store = new WorkbenchStore(state, json);
        String parameters = json.writeValueAsString(Map.of("names", Collections.nCopies(4096, "name")));
        store.dashboard("alpha", 0, board(parameters));
        assertEquals(parameters, new WorkbenchStore(state, json).dashboard("alpha")
                .content().cards().getFirst().parameters());
        String excessive = json.writeValueAsString(Map.of("names", Collections.nCopies(4097, "name")));
        assertThrows(IllegalArgumentException.class, () -> store.dashboard("alpha", 1, board(excessive)));
        assertEquals(1, store.dashboard("alpha").revision());
    }

    @Test
    void save_staleRevisionAndFileLock_failWithoutOverwrite() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("alpha", 0, draft());
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, assertThrows(MetadataFailure.class, () -> store.draft("alpha", 0, draft())).reason());
        try (var channel = FileChannel.open(state.resolve(".workbench/.write.lock"), CREATE, WRITE); var lock = channel.lock()) {
            assertEquals(MetadataFailure.Reason.STORE_BUSY, assertThrows(MetadataFailure.class, () -> store.draft("alpha", 1, draft())).reason());
        }
        assertEquals(1, store.draft("alpha").revision());
        assertEquals(2, store.draft("alpha", 1, draft()).revision());
    }

    @Test
    void read_corruptionAndInvalidTypes_failRatherThanReset() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("alpha", 0, draft());
        Path file = state.resolve(".workbench/drafts/alpha.json");
        for (String content : List.of("{", "null", "{\"revision\":1,\"content\":null}", "{\"revision\":\"1\",\"content\":null}", "{\"revision\":0,\"content\":null}", "{\"revision\":1,\"revision\":2,\"content\":null}")) {
            Files.writeString(file, content);
            assertThrows(java.io.IOException.class, () -> store.draft("alpha"), content);
        }
        var value = new WorkbenchDocuments.Draft(0L, draft().schema(), new WorkbenchDocuments.Editor(Map.of("Person",
                new WorkbenchDocuments.Appearance(null, null, null, 1.0, 2.0, null, Map.of())), Map.of()));
        String malformed = json.writeValueAsString(new WorkbenchDocuments.Document<>(1, value)).replace("\"x\":1.0", "\"x\":\"1.0\"");
        Files.writeString(file, malformed);
        assertThrows(java.io.IOException.class, () -> store.draft("alpha"));
        Files.writeString(file, " ".repeat(1024 * 1024 + 1));
        assertThrows(java.io.IOException.class, () -> store.draft("alpha"));
    }

    @Test
    void validate_invalidDraftAndCardBoundaries_areRejected() throws Exception {
        var store = new WorkbenchStore(state, json);
        assertThrows(IllegalArgumentException.class, () -> store.draft("../escape", 0, draft()));
        assertThrows(IllegalArgumentException.class, () -> store.draft("alpha", -1, draft()));
        assertThrows(IllegalArgumentException.class, () -> store.draft("alpha", 0, null));
        var badAppearance = new WorkbenchDocuments.Appearance(null, null, "red", null, null, null, Map.of());
        var invalid = new WorkbenchDocuments.Draft(0L, draft().schema(), new WorkbenchDocuments.Editor(Map.of("Person", badAppearance), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> store.draft("alpha", 0, invalid));
        for (String parameters : List.of("[]", "null", "{\"x\":null}", "{\"x\":true}", "{\"x\":[[]]}", "{\"x\":1,\"x\":2}", "{} {}"))
            assertThrows(IllegalArgumentException.class, () -> store.dashboard("alpha", 0, board(parameters)), parameters);
        assertThrows(IllegalArgumentException.class, () -> store.dashboard("alpha", 0, new WorkbenchDocuments.Dashboard("概览", Collections.nCopies(25, board("{}").cards().getFirst()))));
        assertThrows(IllegalArgumentException.class, () -> store.dashboard("alpha", 0, new WorkbenchDocuments.Dashboard("概览", Collections.nCopies(2, board("{}").cards().getFirst()))));
        assertThrows(IllegalArgumentException.class, () -> store.dashboard("alpha", 0, new WorkbenchDocuments.Dashboard("概览", null)));
    }

    @Test
    void names_mixedDraftsAndBoards_useBoundedExclusiveCursor() throws Exception {
        var store = new WorkbenchStore(state, json);
        for (String name : List.of("zeta", "alpha", "gamma")) store.draft(name, 0, draft());
        store.dashboard("beta", 0, board("{}"));
        assertEquals(new TreeSet<>(List.of("alpha", "beta")), store.names(null, 2));
        assertEquals(new TreeSet<>(List.of("gamma", "zeta")), store.names("beta", 2));
    }
}
