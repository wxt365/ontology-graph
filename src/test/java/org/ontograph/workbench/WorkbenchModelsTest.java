package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;

import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkbenchModelsTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final String id = "00000000-0000-4000-8000-000000000001";

    WorkbenchDocuments.Draft draft(String name) {
        var schema = MappingVersionsTest.schema(name);
        return new WorkbenchDocuments.Draft(0L, schema, new WorkbenchDocuments.Editor(Map.of("V",
                new WorkbenchDocuments.Appearance("实体", name, "#126e65", 120.5, 240.25, null, Map.of())), Map.of()));
    }

    @Test
    void prepare_freezesEntireDraftAndSurvivesLaterEditsAndRestart() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, draft("a"));
        var intent = store.prepare("example", id, 1);
        assertEquals(64, intent.modelRevision().length());
        var model = store.model("example", intent.modelRevision());
        assertEquals(draft("a"), model.content());
        assertEquals(1, model.draftRevision());
        store.draft("example", 1, draft("b"));
        var restarted = new WorkbenchStore(state, json);
        assertEquals(model, restarted.model("example", intent.modelRevision()));
        assertEquals(intent, restarted.prepare("example", id, 1));
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, assertThrows(MetadataFailure.class, () -> restarted.prepare("example", id, 2)).reason());
        String other = "00000000-0000-4000-8000-000000000002";
        assertThrows(MetadataFailure.class, () -> restarted.prepare("example", other, 1));
        assertNotEquals(intent.modelRevision(), restarted.prepare("example", other, 2).modelRevision());
    }

    @Test
    void prepare_hashCanonicalizesMapOrderAndIncludesEditorAndDraftRevision() throws Exception {
        var properties = new LinkedHashMap<String, String>();
        properties.put("a", "id");
        properties.put("b", "id");
        var reversed = new LinkedHashMap<String, String>();
        reversed.put("b", "id");
        reversed.put("a", "id");
        var first = new WorkbenchStore(state.resolve("first"), json);
        var second = new WorkbenchStore(state.resolve("second"), json);
        java.util.function.Function<Map<String, String>, WorkbenchDocuments.Draft> value = p -> new WorkbenchDocuments.Draft(0L,
                new Schema(Map.of("V", GraphFixtures.mapping("source", "id", null, null, null, null, p)), Map.of()), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
        first.draft("example", 0, value.apply(properties));
        second.draft("example", 0, value.apply(reversed));
        String original = first.prepare("example", id, 1).modelRevision();
        assertEquals(original, second.prepare("example", id, 1).modelRevision());
        first.draft("example", 1, value.apply(properties));
        assertNotEquals(original, first.prepare("example", "00000000-0000-4000-8000-000000000002", 2).modelRevision());
    }

    @Test
    void model_tamperedOrMissingContent_isNeverSubstitutedWithLatestDraft() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, draft("a"));
        var intent = store.prepare("example", id, 1);
        Path file = state.resolve(".workbench/models/example/" + intent.modelRevision() + ".json");
        String original = Files.readString(file);
        for (String malformed : List.of("{", "null", original.replace("实体", "被篡改"), original.replace("120.5", "\"120.5\""))) {
            Files.writeString(file, malformed);
            assertThrows(IOException.class, () -> store.model("example", intent.modelRevision()));
            assertThrows(IOException.class, () -> store.prepare("example", id, 1));
        }
        Files.delete(file);
        assertNull(store.model("example", intent.modelRevision()));
        assertThrows(IOException.class, () -> store.prepare("example", id, 1));
        assertEquals(draft("a"), store.draft("example").content());
    }

    @Test
    void prepare_fileLockAndInvalidInputs_doNotCreateModelOrIntent() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, draft("a"));
        try (var channel = FileChannel.open(state.resolve(".workbench/.write.lock"), CREATE, WRITE); var lock = channel.lock()) {
            assertEquals(MetadataFailure.Reason.STORE_BUSY, assertThrows(MetadataFailure.class, () -> store.prepare("example", id, 1)).reason());
        }
        for (String invalid : Arrays.asList(null, "../outside", "X", id.toUpperCase())) {
            // 纯数字 UUID 的大写等于原值，另用含 a 的值验证大小写合同。
            if (id.equals(invalid)) continue;
            assertThrows(IllegalArgumentException.class, () -> store.prepare("example", invalid, 1));
        }
        assertThrows(IllegalArgumentException.class, () -> store.prepare("example", "AAAAAAAA-0000-4000-8000-000000000001", 1));
        assertThrows(IllegalArgumentException.class, () -> store.prepare("example", id, 0));
        assertThrows(MetadataFailure.class, () -> store.prepare("example", id, 2));
        assertNull(store.intent("example", id));
        assertFalse(Files.exists(state.resolve(".workbench/models")));
    }

    @Test
    void intents_cursorIsExclusiveBoundedAndRecordsRemainGraphScoped() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, draft("a"));
        for (String suffix : List.of("3", "1", "2"))
            store.prepare("example", "00000000-0000-4000-8000-00000000000" + suffix, 1);
        assertEquals(List.of(id), new ArrayList<>(store.intents("example", null, 1)));
        assertEquals(2, store.intents("example", id, 100).size());
        assertTrue(store.intents("other", null, 100).isEmpty());
        Path file = state.resolve(".workbench/publications/example/" + id + ".json");
        Files.writeString(file, "{\"publicationId\":123}");
        assertThrows(IOException.class, () -> store.intent("example", id));
    }
}
