package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.*;
import org.ontograph.metadata.storage.MetadataTestSupport;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 两套独立连接池使用同一权威库，且状态目录互不相同。Doris元数据在此层使用替身。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class SharedMetadataStoreTest {
    @TempDir
    Path state;
    MetadataTestSupport a, b;
    WorkbenchStore first, second;
    String graph;
    ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void open() throws Exception {
        a = new MetadataTestSupport();
        b = new MetadataTestSupport();
        graph = MetadataTestSupport.graph();
        first = new WorkbenchStore(state.resolve("a"), json, a.database);
        second = new WorkbenchStore(state.resolve("b"), json, b.database);
    }

    @AfterEach
    void close() {
        b.close();
        a.close();
    }

    WorkbenchDocuments.Draft draft() {
        return new WorkbenchDocuments.Draft(0L, MappingVersionsTest.schema("a"), new WorkbenchDocuments.Editor(Map.of(), Map.of()));
    }

    QueryAssets.Content content(String name) {
        return new QueryAssets.Content(name, "中文说明", "MATCH (v:V) RETURN v.a", Map.of());
    }

    WorkbenchDocuments.Dashboard board(String target) {
        return new WorkbenchDocuments.Dashboard("跨图概览", List.of(new WorkbenchDocuments.Card("count", "数量", target, "MATCH (n) RETURN count(*)", "{}", "text", 6, 160)));
    }

    long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    }

    PublicationReview.Report report(PublicationReview.Inventory inventory) {
        return new PublicationReview.Report(UUID.randomUUID().toString(), "a".repeat(64), 1, 0, 0, null, "2026-12-11T00:00:00Z", inventory.digest(), true, true, false, null, List.of(), List.of(), List.of(), List.of(), Map.of());
    }

    @Test
    void documents_frozenModelIntentQueryHistoryAndBoardAreVisibleOnOtherNode() throws Exception {
        assertEquals(1, first.draft(graph, 0, draft()).revision());
        var model = first.capture(graph, 1);
        String publication = UUID.randomUUID().toString();
        var intent = first.prepare(graph, publication, 1);
        assertEquals(model, second.model(graph, model.id()));
        assertEquals(intent, second.intent(graph, publication));
        var validation = new QueryAssets.Validation(1, draft().schema(), Map.of("source", Map.of("id", "bigint")));
        String query = UUID.randomUUID().toString();
        var original = first.query(graph, query, 0, content("原修订"), validation);
        first.query(graph, query, 1, content("新修订"), validation);
        var card = new WorkbenchDocuments.Card("query", "历史查询", graph, null, "{}", "table", 12, 320, query, 1L, null, null);
        first.board(graph, "default", 0, new WorkbenchDocuments.Dashboard("固定修订", List.of(card)));
        assertEquals(original, second.query(graph, query, second.board(graph, "default").content().cards().getFirst().queryRevision()));
        assertEquals(2, second.query(graph, query).revision());
        assertEquals(2, second.queryHistory(graph, query, null, 20).items().size());
        assertEquals(Set.of(graph), second.names(null, 100).stream().filter(graph::equals).collect(java.util.stream.Collectors.toSet()));
        assertEquals(Set.of(publication), second.intents(graph, null, 100));
        assertFalse(Files.exists(state.resolve("a")));
        assertFalse(Files.exists(state.resolve("b")), "数据库模式不写入本地状态副本");
    }

    @Test
    void conditionalWrites_twoIndependentPoolsHaveExactlyOneWinner() throws Exception {
        first.draft(graph, 0, draft());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            Callable<String> left = () -> compete(first, start), right = () -> compete(second, start);
            var l = executor.submit(left);
            var r = executor.submit(right);
            start.countDown();
            assertEquals(Set.of("OK", "VERSION_CONFLICT"), Set.of(l.get(5, TimeUnit.SECONDS), r.get(5, TimeUnit.SECONDS)));
        }
        assertEquals(2, second.draft(graph).revision());
    }

    String compete(WorkbenchStore store, CountDownLatch start) throws Exception {
        start.await();
        try {
            store.draft(graph, 1, draft());
            return "OK";
        } catch (MetadataFailure error) {
            return error.reason().name();
        }
    }

    @Test
    void mapping_preparedCommitRollsBackAtomicallyAndIdempotenceSurvivesLaterPublish() throws Exception {
        var mappingA = new MappingStore(state.resolve("a"), json, a.database);
        var mappingB = new MappingStore(state.resolve("b"), json, b.database);
        var publication = new SchemaPublication(UUID.randomUUID().toString(), "a".repeat(64), 0);
        var prepared = mappingA.prepareModel(graph, draft().schema(), publication, null, MappingVersionsTest.metadata());
        assertThrows(IOException.class, () -> a.database.transaction(Set.of(graph), () -> {
            prepared.commit();
            throw new IOException("提交前中断");
        }));
        assertNull(mappingB.current(graph));
        assertNull(mappingB.publication(graph, publication.publicationId()));
        assertEquals(1, prepared.commit().version());
        mappingA.publish(graph, MappingVersionsTest.schema("b"), 1L, MappingVersionsTest.metadata());
        assertEquals(1, mappingB.committedPublication(graph, draft().schema(), publication).version());
        assertEquals(2, mappingB.current(graph).version());
        assertEquals(List.of(2L, 1L), mappingB.versions(graph, null, 10).versions());
        assertEquals(3, mappingB.rollback(graph, 1, 2, MappingVersionsTest.metadata()).version());
        assertEquals(draft().schema(), mappingA.current(graph).schema());
    }

    @Test
    void crossGraphCards_creationAndRemovalCoordinateWithTargetPublication() throws Exception {
        String owner = MetadataTestSupport.graph();
        var before = first.inventory(graph, deadline());
        var priorReport = report(before);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var held = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var publishing = executor.submit(() -> first.reviewed(graph, priorReport, () -> {
                held.countDown();
                try {
                    if (!release.await(2, TimeUnit.SECONDS)) throw new IOException("等待释放超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                return true;
            }));
            assertTrue(held.await(2, TimeUnit.SECONDS));
            var create = executor.submit(() -> second.board(owner, "default", 0, board(graph)));
            assertThrows(TimeoutException.class, () -> create.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(publishing.get(3, TimeUnit.SECONDS));
            assertEquals(1, create.get(3, TimeUnit.SECONDS).revision());
        }
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, assertThrows(MetadataFailure.class, () -> first.reviewed(graph, priorReport, () -> true)).reason());
        var referenced = first.inventory(graph, deadline());
        assertTrue(referenced.boards().stream().anyMatch(board -> board.graph().equals(owner)));
        second.board(owner, "default", 1, new WorkbenchDocuments.Dashboard("移除最后一个引用", List.of()));
        assertNotEquals(referenced.digest(), first.inventory(graph, deadline()).digest());
    }
}
