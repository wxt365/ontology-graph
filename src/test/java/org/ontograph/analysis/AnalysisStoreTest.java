package org.ontograph.analysis;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisStoreTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final Schema schema = new Schema(Map.of("P", new Schema.Mapping("people", "id", null, null, null, null, Map.of())),
            Map.of("R", new Schema.Mapping("relations", "id", "P", "P", "src", "dst", Map.of())));
    private AnalysisJob.Record record(String id, AnalysisJob.State state, AnalysisJob.ResultInfo result) {
        String now = Instant.now().toString();
        return new AnalysisJob.Record(1, id, "g", "local", "00000000-0000-0000-0000-000000000001", "user",
                new WccProjection(1, List.of("P"), List.of("R"), null), schema, now, now,
                state.terminal() ? Instant.now().plusSeconds(60).toString() : null, state,
                new AnalysisJob.Progress(0, 0, 0, 0, 0, Map.of("load", 3L, "compute", 1L, "write", 1L)), null, result);
    }
    private AnalysisRun run() { return new AnalysisRun(AnalysisProperties.DEFAULT, new QueryCancellation(), ignored -> {}); }

    @Test
    void persistence_successPagesSurviveRestartAndValidateCursorScopeAndDigest() throws Exception {
        String id = UUID.randomUUID().toString();
        var rows = new ArrayList<WccEngine.Row>();
        for (int i = 0; i < 2201; i++) rows.add(new WccEngine.Row("v" + i, "v0", 2201));
        try (var store = new AnalysisStore(root, json, AnalysisProperties.DEFAULT)) {
            store.save(record(id, AnalysisJob.State.WRITING, null));
            var info = store.results(id, new WccEngine.Result(rows, 1, "v1:" + "a".repeat(64)), "b".repeat(64), run());
            assertEquals(3, info.pages().size());
            assertThrows(AnalysisFailure.class, () -> store.page(store.find(id), null, 100));
            store.save(record(id, AnalysisJob.State.SUCCEEDED, info));
        }
        var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                AnalysisStoreProbe.class.getName(), root.toString(), id).redirectErrorStream(true).start();
        assertTrue(probe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        String output = new String(probe.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, probe.exitValue(), output);
        assertTrue(output.contains("SUCCEEDED"), output);
        try (var store = new AnalysisStore(root, json, AnalysisProperties.DEFAULT)) {
            var value = store.find(id);
            assertEquals(AnalysisJob.State.SUCCEEDED, value.state());
            var actual = new ArrayList<List<Object>>();
            String cursor = null;
            do {
                var page = store.page(value, cursor, 333); actual.addAll(page.rows()); cursor = page.nextAfter();
            } while (cursor != null);
            assertEquals(rows.stream().map(WccEngine.Row::values).toList(), actual);
            assertThrows(IllegalArgumentException.class, () -> store.page(value, "broken", 1));
            var first = store.page(value, null, 1);
            var other = record(UUID.randomUUID().toString(), AnalysisJob.State.SUCCEEDED, value.result());
            assertThrows(IllegalArgumentException.class, () -> store.page(other, first.nextAfter(), 1));
            Files.writeString(root.resolve(id).resolve("page-0.json"), "[]");
            assertThrows(IOException.class, () -> store.page(value, null, 100));
        }
    }

    @Test
    void recovery_nonterminalNeverResumesAndDeletesPartialArtifactsWhileDirectoryIsExclusive() throws Exception {
        String id = UUID.randomUUID().toString();
        try (var store = new AnalysisStore(root, json, AnalysisProperties.DEFAULT)) {
            store.save(record(id, AnalysisJob.State.LOADING, null));
            Files.writeString(root.resolve(id).resolve("page-0.json"), "[]");
            assertThrows(Exception.class, () -> new AnalysisStore(root, json, AnalysisProperties.DEFAULT));
        }
        try (var store = new AnalysisStore(root, json, AnalysisProperties.DEFAULT)) {
            assertEquals(AnalysisJob.State.INTERRUPTED, store.find(id).state());
            assertFalse(Files.exists(root.resolve(id).resolve("page-0.json")));
            assertThrows(AnalysisFailure.class, () -> store.page(store.find(id), null, 1));
            store.delete(id); assertNull(store.find(id)); assertTrue(store.ids().isEmpty());
        }
    }

    @Test
    void store_rejectsSymbolicLinksAndMalformedRecordsWithoutReplacingEvidence() throws Exception {
        String id = UUID.randomUUID().toString();
        try (var store = new AnalysisStore(root, json, AnalysisProperties.DEFAULT)) {
            store.save(record(id, AnalysisJob.State.FAILED, null));
            Path file = root.resolve(id).resolve("record.json");
            Files.writeString(file, "{\"format\":999}");
            assertThrows(IOException.class, () -> store.find(id));
            assertEquals("{\"format\":999}", Files.readString(file));
        }
        assertThrows(IOException.class, () -> new AnalysisStore(root, json, AnalysisProperties.DEFAULT));
    }

    private AnalysisProperties small(long row, long work, long result, long disk) {
        var b = AnalysisProperties.DEFAULT;
        return new AnalysisProperties("", 1, 0, 1, 10, 10, org.springframework.util.unit.DataSize.ofBytes(work),
                org.springframework.util.unit.DataSize.ofBytes(result), org.springframework.util.unit.DataSize.ofBytes(disk),
                org.springframework.util.unit.DataSize.ofBytes(row), 10000, 5, 1000, 1000, 1000);
    }

    @Test
    void results_rowWorkResultAndDiskBudgetsRejectWithoutSuccessfulPrefix() throws Exception {
        for (String constraint : List.of("ROW_BYTES", "WORK_BYTES", "RESULT_BYTES", "DISK_BYTES")) {
            var limits = switch (constraint) {
                case "ROW_BYTES" -> small(256, 16L * 1024 * 1024, 1024 * 1024, 32L * 1024 * 1024);
                case "WORK_BYTES" -> small(256, 256, 1024 * 1024, 32L * 1024 * 1024);
                case "RESULT_BYTES" -> small(256, 16L * 1024 * 1024, 256, 32L * 1024 * 1024);
                default -> small(256, 16L * 1024 * 1024, 256, 4L * 1024 * 1024);
            };
            Path path = root.resolve(constraint);
            String id = UUID.randomUUID().toString();
            try (var store = new AnalysisStore(path, json, limits)) {
                store.save(record(id, AnalysisJob.State.WRITING, null));
                var rows = new ArrayList<WccEngine.Row>();
                for (int i = 0; i < (constraint.equals("DISK_BYTES") ? 1 : 10); i++)
                    rows.add(new WccEngine.Row(constraint.equals("ROW_BYTES") ? "v".repeat(400) : "vertex" + i + "x".repeat(24), "v", 1));
                var run = new AnalysisRun(limits, new QueryCancellation(), ignored -> {});
                var error = assertThrows(AnalysisFailure.class, () -> store.results(id,
                        new WccEngine.Result(rows, 10, "v1:" + "a".repeat(64)), "b".repeat(64), run));
                assertEquals(constraint, error.detail().constraint());
                assertThrows(AnalysisFailure.class, () -> store.page(store.find(id), null, 100));
                store.discardResults(id);
            }
        }
    }


    @Test
    void recordEnvelope_detectsValidJsonFieldMutationAndDoesNotInitializeUnmarkedExistingState() throws Exception {
        String id = UUID.randomUUID().toString();
        Path path = root.resolve("marked");
        try (var store = new AnalysisStore(path, json, AnalysisProperties.DEFAULT)) {
            store.save(record(id, AnalysisJob.State.FAILED, null));
            Path record = path.resolve(id).resolve("record.json");
            var value = json.readTree(Files.readString(record));
            ((com.fasterxml.jackson.databind.node.ObjectNode) value.at("/value/projection")).put("mappingVersion", 2);
            Files.writeString(record, value.toString());
            assertThrows(IOException.class, () -> store.find(id));
        }
        Path unmarked = root.resolve("unmarked"); Files.createDirectory(unmarked);
        Files.writeString(unmarked.resolve("unknown.json"), "{}");
        assertThrows(IOException.class, () -> new AnalysisStore(unmarked, json, AnalysisProperties.DEFAULT));
        assertFalse(Files.exists(unmarked.resolve(".format")));
        assertEquals("{}", Files.readString(unmarked.resolve("unknown.json")));
    }

}
