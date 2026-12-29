package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.sql.Query;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.Schema;
import org.ontograph.service.GraphService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelComparisonTest {
    @TempDir
    Path state;

    WorkbenchDocuments.Draft draft(Schema schema) {
        return new WorkbenchDocuments.Draft(0L, schema, new WorkbenchDocuments.Editor(Map.of(), Map.of()));
    }

    @Test
    void compare_keyOrderDisplayAndStableLogicalIds_areAllVisibleWithoutInventingActualTypes() {
        String id = LogicalModelTest.id(1);
        var a = LogicalModelTest.vertex("P");
        var b = LogicalModelTest.rename(a, "Person");
        var before = new WorkbenchDocuments.Draft(0L, null, null, new LogicalModel(1, Map.of(id, a), Map.of()));
        var after = new WorkbenchDocuments.Draft(1L, null, null, new LogicalModel(1, Map.of(id, b), Map.of()));
        var result = ModelComparison.compare("example", new WorkbenchService.VersionModel(1, "a".repeat(64), before), new WorkbenchService.VersionModel(2, "b".repeat(64), after));
        assertTrue(result.changes().stream().anyMatch(c -> c.path().equals("schema.vertices.P") && c.operation().equals("REMOVE")));
        assertTrue(result.changes().stream().anyMatch(c -> c.path().startsWith("logical.vertices." + id) && c.operation().equals("CHANGE")));
        assertFalse(result.changes().stream().anyMatch(c -> c.category().equals("COLUMN_TYPE")), "过去的Doris元数据不能靠今天的数据推测");
        assertThrows(UnsupportedOperationException.class, () -> result.changes().clear());
    }

    @Test
    void schemaOnlyAndReverseComparison_keepExactVersionAndDirection() {
        var before = new WorkbenchService.VersionModel(Long.MAX_VALUE - 1, null, draft(MappingVersionsTest.schema("old")));
        var after = new WorkbenchService.VersionModel(Long.MAX_VALUE, null, draft(MappingVersionsTest.schema("new")));
        var result = ModelComparison.compare("example", before, after);
        assertEquals(Long.MAX_VALUE, result.afterVersion());
        assertNull(result.beforeModelRevision());
        assertTrue(result.changes().stream().anyMatch(c -> c.operation().equals("REMOVE") && c.path().endsWith(".old")));
        var reverse = ModelComparison.compare("example", after, before);
        assertTrue(reverse.changes().stream().anyMatch(c -> c.operation().equals("ADD") && c.path().endsWith(".old")));
        assertTrue(ModelComparison.compare("example", before, before).changes().isEmpty());
    }

    @Test
    void tooManyDifferences_failWholeComparison() {
        var old = new LinkedHashMap<String, Schema.Mapping>();
        var next = new LinkedHashMap<String, Schema.Mapping>();
        for (int i = 0; i < 65; i++) {
            var a = new LinkedHashMap<String, String>();
            var b = new LinkedHashMap<String, String>();
            for (int j = 0; j < 64; j++) {
                a.put("p" + j, "old");
                b.put("p" + j, "new");
            }
            old.put("V" + i, GraphFixtures.mapping("source", "id", null, null, null, null, a));
            next.put("V" + i, GraphFixtures.mapping("source", "id", null, null, null, null, b));
        }
        assertThrows(Query.ResultLimit.class, () -> ModelComparison.compare("example", new WorkbenchService.VersionModel(1, null, draft(new Schema(old, Map.of()))), new WorkbenchService.VersionModel(2, null, draft(new Schema(next, Map.of())))));
    }

    @Test
    void comparison_missingVersionReleasesSlotAndConcurrentReadsAreBounded() throws Exception {
        var graphs = mock(GraphService.class);
        var service = new WorkbenchService(state, new ObjectMapper(), graphs);
        var published = new GraphService.PublishedSchema(1, MappingVersionsTest.schema("a"), "example");
        when(graphs.schemaVersion("example", 1)).thenReturn(published);
        when(graphs.schemaVersion("example", 2)).thenThrow(new MetadataFailure(MetadataFailure.Reason.VERSION_NOT_FOUND, "不存在"));
        assertThrows(MetadataFailure.class, () -> service.compareVersions("example", 1, 2));
        assertTrue(service.compareVersions("example", 1, 1).changes().isEmpty());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(graphs.schemaVersion("example", 1)).thenAnswer(i -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return published;
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var pending = workers.submit(() -> service.compareVersions("example", 1, 1));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(Query.Busy.class, () -> service.compareVersions("example", 1, 1));
                release.countDown();
                assertTrue(pending.get(5, TimeUnit.SECONDS).changes().isEmpty());
            } finally {
                release.countDown();
            }
        }
        assertThrows(IllegalArgumentException.class, () -> service.compareVersions("example", 0, 1));
    }
}
