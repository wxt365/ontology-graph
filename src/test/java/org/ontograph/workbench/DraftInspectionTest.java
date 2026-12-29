package org.ontograph.workbench;

import org.ontograph.GraphFixtures;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.ontograph.executor.QueryCancellation;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.Schema;
import org.ontograph.metadata.SchemaPublication;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.quality.DataQuality;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DraftInspectionTest {
    @TempDir
    Path state;

    Schema schema() {
        var vertex = GraphFixtures.mapping("source", "id", null, null, null, null, Map.of("age", "id"));
        var edge = GraphFixtures.mapping("source", "edge_id", "P", "P", "src", "dst", Map.of("weight", "weight"));
        return new Schema(Map.of("P", vertex), Map.of("R", edge));
    }

    WorkbenchDocuments.Editor editor(String type) {
        return new WorkbenchDocuments.Editor(Map.of("P", new WorkbenchDocuments.Appearance(null, null, null, null, null, null,
                Map.of("age", new WorkbenchDocuments.PropertyInfo(type, null, null)))), Map.of());
    }

    Connection metadata() throws Exception {
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(call -> {
            var rows = mock(ResultSet.class);
            var position = new java.util.concurrent.atomic.AtomicInteger(-1);
            String[] names = {"id", "edge_id", "src", "dst", "weight"};
            when(rows.next()).thenAnswer(next -> position.incrementAndGet() < names.length);
            when(rows.getString(1)).thenAnswer(get -> names[position.get()]);
            when(rows.getString(2)).thenAnswer(get -> position.get() == 4 ? "double" : "bigint");
            return rows;
        });
        return db;
    }

    @Test
    void select_ignoresUnmappedUnrelatedElementsAndIncludesIdentityDependencies() {
        var mappings = new LinkedHashMap<>(schema().vertices());
        mappings.put("Unmapped", GraphFixtures.mapping("", "", null, null, null, null, Map.of()));
        mappings.put("Child", mappings.get("P"));
        var draft = new Schema(mappings, schema().edges(), Map.of("Child", "P"));
        assertEquals(Set.of("Child", "P"), DraftInspection.select(draft, DataQuality.Target.VERTEX, "Child").vertices().keySet());
        assertEquals(Set.of("P"), DraftInspection.select(draft, DataQuality.Target.EDGE, "R").vertices().keySet());
        assertThrows(IllegalArgumentException.class, () -> DraftInspection.select(draft, DataQuality.Target.VERTEX, "Unmapped"));
        assertThrows(IllegalArgumentException.class, () -> DraftInspection.select(draft, DataQuality.Target.EDGE, "missing"));
        assertThrows(IllegalArgumentException.class, () -> DraftInspection.select(draft, DataQuality.Target.VERTEX, "P) RETURN 1"));
        var cyclic = new Schema(mappings, Map.of(), Map.of("Child", "P", "P", "Child"));
        assertThrows(IllegalArgumentException.class, () -> DraftInspection.select(cyclic, DataQuality.Target.VERTEX, "Child"));
    }

    @Test
    void inspect_reusesMetadataAndReportsExpectedTypeMismatchPerProperty() throws Exception {
        var db = metadata();
        var report = DraftInspection.inspect(schema(), editor("integer"), db, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), new QueryCancellation());
        assertTrue(report.valid());
        assertEquals(2, report.elements().size());
        verify(db, times(1)).prepareStatement(anyString());
        assertEquals("MATCHED", report.elements().getFirst().properties().getFirst().status());
        var mismatch = DraftInspection.inspect(schema(), editor("string"), metadata(), System.nanoTime() + TimeUnit.SECONDS.toNanos(5), new QueryCancellation());
        assertFalse(mismatch.valid());
        assertEquals("PROPERTY_TYPE_MISMATCH", mismatch.elements().getFirst().issues().getFirst().code());
        assertEquals("schema.vertices.P.properties.age", mismatch.elements().getFirst().issues().getFirst().path());
        assertThrows(IllegalArgumentException.class, () -> DraftInspection.requireValid(mismatch));
    }

    @Test
    void inspect_structuralFailuresAreLocalAndDeadlineOrCancellationDoesNotBecomePass() throws Exception {
        var draft = WorkbenchStoreTest.draft();
        var source = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, source, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        var invalid = service.inspectDraft(draft);
        assertFalse(invalid.valid());
        assertEquals("SKIPPED", invalid.elements().getFirst().mapping());
        verifyNoInteractions(source);
        var db = metadata();
        assertThrows(SQLTimeoutException.class, () -> DraftInspection.inspect(schema(), editor("unknown"), db, System.nanoTime() - 1, new QueryCancellation()));
        verifyNoInteractions(db);
        var cancelled = new QueryCancellation();
        cancelled.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> DraftInspection.inspect(schema(), editor("unknown"), db, Long.MAX_VALUE, cancelled));
        verifyNoInteractions(db);
    }

    @Test
    void expectedTypes_haveExplicitDorisFamiliesWithoutImplicitConversion() {
        for (String type : List.of("bigint", "largeint", "int(11)"))
            assertTrue(DraftInspection.compatible("integer", type));
        assertTrue(DraftInspection.compatible("decimal", "decimalv3(38,9)"));
        assertTrue(DraftInspection.compatible("datetime", "datetimev2(6)"));
        assertTrue(DraftInspection.compatible("enum", "varchar(64)"));
        assertTrue(DraftInspection.compatible("unknown", "array<int>"));
        assertFalse(DraftInspection.compatible("integer", "decimal(20,0)"));
        assertFalse(DraftInspection.compatible("boolean", "tinyint(1)"));
        assertFalse(DraftInspection.compatible("double", "largeint"));
        assertFalse(DraftInspection.compatible("string", "jsonb"));
    }

    @Test
    void publish_expectedTypesUseSameColumnsAndRejectBeforeCommitThenKeepIdempotentRetry() throws Exception {
        var store = new MappingStore(state, new ObjectMapper());
        var db = metadata();
        var first = new SchemaPublication("00000000-0000-4000-8000-000000000001", "a".repeat(64), 0);
        assertThrows(IllegalArgumentException.class, () -> store.publishModel("example", schema(), first, columns -> DraftInspection.requireExpectedTypes(schema(), editor("string"), columns), db));
        assertNull(store.current("example"));
        assertEquals("PREPARED", store.publication("example", first.publicationId()).status());
        var next = new SchemaPublication("00000000-0000-4000-8000-000000000002", "b".repeat(64), 0);
        clearInvocations(db);
        assertEquals(1, store.publishModel("example", schema(), next, columns -> DraftInspection.requireExpectedTypes(schema(), editor("integer"), columns), db).version());
        verify(db, times(1)).prepareStatement(anyString());
        clearInvocations(db);
        assertEquals(1, store.publishModel("example", schema(), next, columns -> {
            throw new AssertionError("不能重复校验已提交请求");
        }, db).version());
        verifyNoInteractions(db);
    }

    @Test
    void previewAndInspect_connectionFailureReleaseSharedSlotAndInvalidLimitsNeverBorrow() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("down"));
        var service = GraphServiceFixture.create(new ObjectMapper(), state, source, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        var draft = new WorkbenchDocuments.Draft(0L, schema(), editor("unknown"));
        var model = new WorkbenchDocuments.ModelRevision("a".repeat(64), 1, draft);
        assertThrows(SQLException.class, () -> service.preview("example", model, DataQuality.Target.VERTEX, "P", 1));
        assertThrows(SQLException.class, () -> service.inspectDraft(draft));
        assertThrows(IllegalArgumentException.class, () -> service.preview("example", model, DataQuality.Target.EDGE, "R", 101));
        verify(source, times(2)).getConnection();
    }

    @Test
    void qualityScope_keepsOnlyRequestedMappingsAndExplicitEmptyScopeNeedsNoConnection() throws Exception {
        var vertices = new LinkedHashMap<>(schema().vertices());
        vertices.put("Unmapped", WorkbenchStoreTest.draft().schema().vertices().get("Person"));
        var draft = new WorkbenchDocuments.Draft(0L, new Schema(vertices, schema().edges()), editor("unknown"));
        var scoped = new DataQuality.Options(List.of(), List.of("R"), List.of(DataQuality.Rule.DANGLING_SOURCE), 5000, 0, 128);
        assertEquals(Set.of("P"), DraftInspection.qualitySchema(draft.schema(), scoped).vertices().keySet());
        var source = mock(DataSource.class);
        var service = GraphServiceFixture.create(new ObjectMapper(), state, source, 1, new QueryMetrics(new SimpleMeterRegistry(), 0));
        var report = service.draftQuality(draft, new DataQuality.Options(List.of(), List.of(), null, 5000, 0, 128));
        assertEquals(0, report.plannedChecks());
        assertTrue(report.complete());
        verifyNoInteractions(source);
    }

}
