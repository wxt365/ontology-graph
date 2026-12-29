package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;

import static org.junit.jupiter.api.Assertions.*;

class PublicationReviewTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    static final String ID = QueryAssetsTest.ID;

    Schema schema(List<String> ids) {
        return Schema.validate(new Schema(Map.of("P", GraphFixtures.mapping("source", null, null, null, null, null, Map.of("name", "name"), ids, null, null)), Map.of()));
    }

    WorkbenchDocuments.Editor editor(double x, String type) {
        return new WorkbenchDocuments.Editor(Map.of("P", new WorkbenchDocuments.Appearance("人员", "说明", "#112233", x, 2.0, null, Map.of("name", new WorkbenchDocuments.PropertyInfo(type, "姓名", null)))), Map.of());
    }

    long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    }

    PublicationReview.Report report(PublicationReview.Inventory inventory) {
        return new PublicationReview.Report(ID, "a".repeat(64), 1, 0, 0, null, "now", inventory.digest(), true, true, false, new DraftInspection.Report(true, "now", 0, List.of(), List.of()), List.of(new PublicationReview.Change("x", "PRESENTATION", "CHANGE", 1.0, 2.0, false)), List.of(), List.of(), List.of(), Map.of());
    }

    @Test
    void diff_keyOrderExpectedTypeAndDisplaySeparateRisk() {
        var changes = PublicationReview.diff(schema(List.of("a", "b")), editor(1, "string"), schema(List.of("b", "a")), editor(3, "integer"));
        assertTrue(changes.stream().anyMatch(c -> c.path().endsWith("idColumns") && c.risky()));
        assertTrue(changes.stream().anyMatch(c -> c.category().equals("EXPECTED_TYPE") && c.risky()));
        assertTrue(changes.stream().anyMatch(c -> c.path().endsWith(".x") && !c.risky()));
        var single = new Schema(Map.of("P", GraphFixtures.mapping("source", "a", null, null, null, null, Map.of("name", "name"))), Map.of());
        assertTrue(PublicationReview.diff(single, null, schema(List.of("a")), null).isEmpty());
    }

    @Test
    void inventory_allHistoryAndForeignCardsAreBoundToDigest_andWritesCannotInterleaveCommit() throws Exception {
        var store = new WorkbenchStore(state, json);
        var validation = new QueryAssets.Validation(1, schema(List.of("id")), Map.of());
        var content = new QueryAssets.Content("查询", null, "MATCH (n:P) RETURN n.name", Map.of());
        store.query("example", ID, 0, content, validation);
        store.query("example", ID, 1, content, validation);
        var card = new WorkbenchDocuments.Card("a", "跨图引用", "example", "MATCH (n:P) RETURN n.name", "{}", "table", 6, 320);
        store.dashboard("foreign", 0, new WorkbenchDocuments.Dashboard("其他图看板", List.of(card)));
        var inventory = store.inventory("example", deadline());
        assertEquals(2, inventory.queries().size());
        assertTrue(inventory.boards().stream().anyMatch(b -> b.graph().equals("foreign")));
        var saved = store.saveReview("example", report(inventory), deadline());
        assertEquals(saved, store.review("example", ID, saved.digest()));
        var executor = Executors.newSingleThreadExecutor();
        try {
            assertEquals(7, store.reviewed("example", saved.report(), () -> {
                var write = executor.submit(() -> {
                    var failure = assertThrows(MetadataFailure.class, () -> new WorkbenchStore(state, json).dashboard("foreign", 1, new WorkbenchDocuments.Dashboard("并发", List.of(card))));
                    assertEquals(MetadataFailure.Reason.STORE_BUSY, failure.reason());
                });
                try {
                    write.get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new java.io.IOException(e);
                }
                return 7;
            }));
        } finally {
            executor.shutdownNow();
        }
        store.dashboard("foreign", 1, new WorkbenchDocuments.Dashboard("新配置", List.of(card)));
        var called = new AtomicBoolean();
        assertThrows(MetadataFailure.class, () -> store.reviewed("example", saved.report(), () -> {
            called.set(true);
            return 0;
        }));
        assertFalse(called.get());
        Path path = state.resolve(".workbench/publication-reviews/example/" + ID + "/" + saved.digest() + ".json");
        Files.writeString(path, Files.readString(path).replace("now", "changed"));
        assertThrows(java.io.IOException.class, () -> store.review("example", ID, saved.digest()));
    }

    @Test
    void inventory_expiredBudgetReleasesLock() throws Exception {
        var store = new WorkbenchStore(state, json);
        assertThrows(java.sql.SQLTimeoutException.class, () -> store.inventory("example", System.nanoTime() - 1));
        assertNotNull(store.inventory("example", deadline()));
    }
}
