package org.ontograph.workbench;

import java.nio.file.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MetadataFailure;
import org.ontograph.quality.DataQuality;

import static org.junit.jupiter.api.Assertions.*;

class DraftReportsTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();

    @Test
    void captureAndReports_bindRevisionAndSurviveRestartWithoutPublicationIntent() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, WorkbenchStoreTest.draft());
        assertNull(store.captured("example", 1));
        var model = store.capture("example", 1);
        assertEquals(model, store.captured("example", 1));
        var report = new DraftInspection.Report(false, "2026-12-10T00:00:00Z", 1, List.of(new DraftInspection.Issue("schema", "INVALID_STRUCTURE", "未映射")), List.of());
        store.report("validation", "example", model.id(), report);
        var options = new DataQuality.Options(List.of(), List.of(), null, 5000, 0, 128);
        var quality = new DraftInspection.QualityReport("2026-12-10T00:00:01Z", options, new DataQuality.Report(true, true, 0, 0, 0, List.of()));
        store.report("quality", "example", model.id(), quality);
        var restarted = new WorkbenchStore(state, json);
        assertEquals(report, restarted.report("validation", "example", model.id(), DraftInspection.Report.class));
        assertEquals(quality, restarted.report("quality", "example", model.id(), DraftInspection.QualityReport.class));
        assertTrue(store.intents("example", null, 20).isEmpty());
        assertFalse(Files.exists(state.resolve("example.json")));
        store.draft("example", 1, WorkbenchStoreTest.draft());
        assertThrows(MetadataFailure.class, () -> store.capture("example", 1));
        assertThrows(MetadataFailure.class, () -> store.captured("example", 1));
        assertEquals(report, restarted.report("validation", "example", model.id(), DraftInspection.Report.class));
        var next = store.capture("example", 2);
        assertNotEquals(model.id(), next.id());
        assertNull(store.report("validation", "example", next.id(), DraftInspection.Report.class));
    }

    @Test
    void read_corruptedReportNeverBecomesPassOrUsesOtherModelReport() throws Exception {
        var store = new WorkbenchStore(state, json);
        store.draft("example", 0, WorkbenchStoreTest.draft());
        var model = store.capture("example", 1);
        var report = new DraftInspection.Report(true, "2026-12-10T00:00:00Z", 1, List.of(), List.of());
        store.report("validation", "example", model.id(), report);
        Path file = state.resolve(".workbench/reviews/example/" + model.id() + "/validation.json");
        String original = Files.readString(file);
        for (String value : List.of("{", "null", original.replace("\"valid\":true", "\"valid\":false"), original.replace(model.id(), "b".repeat(64)))) {
            Files.writeString(file, value);
            assertThrows(java.io.IOException.class, () -> store.report("validation", "example", model.id(), DraftInspection.Report.class));
        }
        Files.writeString(file, original);
        Files.delete(state.resolve(".workbench/models/example/" + model.id() + ".json"));
        assertThrows(java.io.IOException.class, () -> store.report("validation", "example", model.id(), DraftInspection.Report.class));
    }
}
