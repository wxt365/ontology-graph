package org.ontograph.workbench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.executor.QueryCancellation;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 通过公开门面验证跨职责协作，FILE与两种真实元数据库复用同一行为合同。
 */
abstract class WorkbenchCompositionContract {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final GraphService graphs = mock(GraphService.class);
    final String graph = "flow-" + UUID.randomUUID().toString().replace("-", "");
    MetadataStorage leftStorage, rightStorage;
    WorkbenchService left, right;

    MetadataStorage openStorage() {
        return null;
    }

    @BeforeEach
    void open() throws Exception {
        try {
            leftStorage = openStorage();
            rightStorage = openStorage();
            left = new WorkbenchService(state.resolve("left"), json, graphs, leftStorage);
            right = new WorkbenchService(state.resolve(leftStorage == null ? "left" : "right"), json, graphs, rightStorage);
        } catch (Exception | Error error) {
            close();
            throw error;
        }
    }

    @AfterEach
    void close() {
        try {
            if (rightStorage != null) rightStorage.close();
        } finally {
            if (leftStorage != null) leftStorage.close();
        }
    }

    void assertNoLocalDatabaseCopy() {
        if (leftStorage != null) {
            assertFalse(Files.exists(state.resolve("left")));
            assertFalse(Files.exists(state.resolve("right")));
        }
    }

    boolean inMetadataTransaction() {
        return leftStorage != null && leftStorage.database().inTransaction()
                || rightStorage != null && rightStorage.database().inTransaction();
    }

    @Test
    void draftReviewAndPublication_shareFrozenRevisionAndPreserveNewerDraftAcrossInstances() throws Exception {
        var draft = WorkbenchStoreTest.draft();
        var report = new DraftInspection.Report(true, "2026-12-12T00:00:00Z", 1, List.of(), List.of());
        when(graphs.inspectDraft(draft)).thenAnswer(call -> {
            assertFalse(inMetadataTransaction(), "Doris检查不能被提取服务包进元数据库事务");
            return report;
        });
        assertEquals(1, left.draft(graph, 0, draft).revision());
        var validation = left.validateDraft(graph, 1);
        String id = UUID.randomUUID().toString();
        var intent = right.prepare(graph, id, 1);
        assertEquals(validation.modelRevision(), intent.modelRevision());
        assertEquals(report, right.modelReviews(graph, intent.modelRevision()).validation().report());
        assertEquals("PREPARED", right.publication(graph, id).status());
        var newer = new WorkbenchDocuments.Draft(1L, draft.schema(), draft.editor(), draft.logical());
        left.draft(graph, 1, newer);
        assertEquals(newer, right.draft(graph).content());
        assertEquals(draft, right.model(graph, intent.modelRevision()).content());
        assertEquals(report, right.modelReviews(graph, intent.modelRevision()).validation().report());
        assertNull(right.draftReviews(graph, 2).modelRevision(), "读取新草稿报告不能隐式冻结或借用旧报告");
        assertEquals(1, right.publications(graph, null, 20).items().size());
        verify(graphs, times(1)).inspectDraft(draft);
        assertNoLocalDatabaseCopy();
    }

    @Test
    void boundCard_keepsOriginalQueryRevisionExactParametersAndCancellationAcrossServices() throws Exception {
        String query = UUID.randomUUID().toString();
        var schema = MappingVersionsTest.schema("a");
        var snapshot = new GraphService.PublishedSchema(1, schema, graph);
        var validation = new QueryAssets.Validation(1, schema, Map.of());
        var definition = Map.of("amount", new QueryAssets.Parameter(QueryAssets.Type.INTEGER, true, "9223372036854775807"));
        var original = new QueryAssets.Content("原查询", "精确参数", "MATCH (n:V {a:$amount}) RETURN n.a", definition);
        var newer = new QueryAssets.Content("新查询", "不自动升级", "MATCH (n:V {a:$amount}) RETURN count(n)", definition);
        when(graphs.schema(graph)).thenReturn(Optional.of(snapshot));
        when(graphs.validateAsset(same(snapshot), any(), anyMap())).thenAnswer(call -> {
            assertFalse(inMetadataTransaction());
            return validation;
        });
        left.saveQuery(graph, query, 0, 1, original);
        left.saveQuery(graph, query, 1, 1, newer);
        var card = new WorkbenchDocuments.Card("count", "固定查询", graph, null, "{}", "table", 12, 320, query, 1L, null, null);
        right.board(graph, "default", 0, new WorkbenchDocuments.Dashboard("看板", List.of(card)));
        var cancellation = new QueryCancellation();
        when(graphs.validateAsset(same(snapshot), any(), anyMap(), same(cancellation))).thenAnswer(call -> {
            assertFalse(inMetadataTransaction());
            return validation;
        });
        var result = new GraphService.Result(1, List.of("a"), List.of(List.of(1)), false);
        when(graphs.query(same(snapshot), eq(original.cypher()), anyMap(), same(cancellation))).thenAnswer(call -> {
            assertFalse(inMetadataTransaction());
            Map<String, Object> values = call.getArgument(2);
            assertEquals("9223372036854775807", values.get("amount").toString());
            return result;
        });
        assertSame(result, left.executeCard(graph, "default", "count", 1, null, cancellation));
        assertEquals(1, right.board(graph, "default").content().cards().getFirst().queryRevision());
        assertEquals(2, right.previewUpgrade(graph, "default", "count", 1, 2, null).candidate().revision());
        cancellation.cancel();
        assertThrows(QueryCancellation.Cancelled.class, () -> left.executeCard(graph, "default", "count", 1, null, cancellation));
        verify(graphs, times(1)).query(same(snapshot), eq(original.cypher()), anyMap(), same(cancellation));
        assertNoLocalDatabaseCopy();
    }

    @Test
    void saveQuery_mappingAdvancesDuringDorisValidation_rechecksBeforeWritingAsset() throws Exception {
        String query = UUID.randomUUID().toString();
        var schema = MappingVersionsTest.schema("a");
        var advanced = new AtomicBoolean();
        when(graphs.schema(graph)).thenAnswer(call -> Optional.of(new GraphService.PublishedSchema(advanced.get() ? 2 : 1, schema, graph)));
        when(graphs.validateAsset(any(), any(), anyMap())).thenAnswer(call -> {
            assertFalse(inMetadataTransaction());
            advanced.set(true);
            return new QueryAssets.Validation(1, schema, Map.of());
        });
        var content = new QueryAssets.Content("查询", null, "MATCH (n:V) RETURN n.a", Map.of());
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT,
                assertThrows(MetadataFailure.class, () -> left.saveQuery(graph, query, 0, 1, content)).reason());
        assertNull(right.queryAsset(graph, query, null));
        assertTrue(right.queries(graph, null, 20).items().isEmpty());
        assertNoLocalDatabaseCopy();
    }

    @Test
    void committedRetry_readsOriginalEvidenceWithoutRepeatingDorisWork() throws Exception {
        left.draft(graph, 0, WorkbenchStoreTest.draft());
        String id = UUID.randomUUID().toString();
        var intent = left.prepare(graph, id, 1);
        var committed = intent.publication().result(1L);
        when(graphs.publication(graph, id)).thenReturn(committed);
        // 使用第二个门面恢复；模型读取失败由页面另行核验，已确认提交不能被抹掉。
        assertEquals(committed, right.publish(graph, id, intent.modelRevision()));
        verify(graphs, never()).publishModel(anyString(), any(), any(), any(), any());
        verify(graphs, never()).preparePublication(anyString(), any(), any(), any(), any());
        verify(graphs, never()).reviewModel(any(), any(), anyList(), anyLong());
        assertNoLocalDatabaseCopy();
    }

    @Test
    void firstPublish_usesRealGraphAndStorageCoordination_thenRetryNeedsNoDoris() throws Exception {
        var source = mock(DataSource.class);
        var db = MappingVersionsTest.metadata();
        when(source.getConnection()).thenAnswer(call -> {
            assertFalse(inMetadataTransaction(), "源端元数据检查必须在短提交事务外完成");
            return db;
        });
        var registry = new SimpleMeterRegistry();
        var otherRegistry = new SimpleMeterRegistry();
        try {
            var engine = GraphServiceFixture.create(json, state.resolve("left"), source, 1, new QueryMetrics(registry, 0),
                    TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, leftStorage);
            var service = new WorkbenchService(state.resolve("left"), json, engine, leftStorage);
            var draft = new WorkbenchDocuments.Draft(0L, MappingVersionsTest.schema("a"), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
            service.draft(graph, 0, draft);
            String id = UUID.randomUUID().toString();
            var intent = service.prepare(graph, id, 1);
            var review = service.reviewPublication(graph, id, intent.modelRevision());
            assertTrue(review.report().canCommit());
            var committed = service.publish(graph, id, intent.modelRevision(), review.digest(), true);
            assertEquals("COMMITTED", committed.status());
            assertEquals(1, committed.version());
            var otherEngine = GraphServiceFixture.create(json, state.resolve(leftStorage == null ? "left" : "right"), source, 1,
                    new QueryMetrics(otherRegistry, 0), TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, rightStorage);
            var other = new WorkbenchService(state.resolve(leftStorage == null ? "left" : "right"), json, otherEngine, rightStorage);
            assertEquals(draft.schema(), other.versionModel(graph, 1).content().schema());
            clearInvocations(source);
            doThrow(new java.sql.SQLException("模拟Doris暂不可用")).when(source).getConnection();
            assertEquals(committed, other.publish(graph, id, intent.modelRevision()));
            verifyNoInteractions(source);
            assertNoLocalDatabaseCopy();
        } finally {
            registry.close();
            otherRegistry.close();
        }
    }
}
