package org.ontograph.workbench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MappingVersionsTest;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.executor.frontier.ShortestPathLimits;
import org.ontograph.executor.frontier.TraversalLimits;
import org.ontograph.executor.sql.Query;
import org.ontograph.observability.QueryMetrics;
import org.ontograph.service.GraphService;
import org.ontograph.service.GraphServiceFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 文件与真实元数据库复用页边界、别名、历史可见性和损坏拒绝合同。
 */
abstract class WorkbenchPagingContract {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final String graph = "page-" + UUID.randomUUID().toString().replace("-", "");
    WorkbenchStore store;
    MetadataDatabase database;

    MetadataDatabase openDatabase() {
        return null;
    }

    @BeforeEach
    void open() throws Exception {
        database = openDatabase();
        store = new WorkbenchStore(state, json, database);
    }

    static String id(int value) {
        return "00000000-0000-4000-8000-" + String.format(java.util.Locale.ROOT, "%012d", value);
    }

    QueryAssets.Content content(String name) {
        return new QueryAssets.Content(name, null, "MATCH (n:V) RETURN n.a", Map.of());
    }

    QueryAssets.Validation validation() {
        return new QueryAssets.Validation(1, MappingVersionsTest.schema("a"), Map.of());
    }

    Path path(String relative) {
        return state.resolve(".workbench").resolve(relative);
    }

    void write(Path path, byte[] bytes) throws Exception {
        if (database == null) {
            Files.createDirectories(path.getParent());
            Files.write(path, bytes);
        } else {
            String key = state.relativize(path).toString().replace('\\', '/');
            String owner = MetadataDocuments.graphKey(key);
            database.transactionIo(List.of(owner), () -> {
                database.write(owner, key, bytes);
                return null;
            });
        }
    }

    byte[] read(Path path) throws Exception {
        return database == null ? Files.readAllBytes(path) : database.read(state.relativize(path).toString().replace('\\', '/'), 2 * 1024 * 1024);
    }

    void delete(Path path) throws Exception {
        if (database == null) Files.delete(path);
        else removeDatabaseDocument(state.relativize(path).toString().replace('\\', '/'));
    }

    void removeDatabaseDocument(String key) throws Exception {
        throw new UnsupportedOperationException();
    }

    @Test
    void queries_exclusiveCursorIgnoresNonCanonicalNamesAndDoesNotDecodeOffPageBodies() throws Exception {
        var documents = new MetadataDocuments(state, database);
        assertThrows(IllegalArgumentException.class, () -> documents.uuidNames(state.resolve("../outside"), null, 1));
        assertThrows(IllegalArgumentException.class, () -> documents.uuidNames(state, null, 1));
        for (int value : new int[]{6, 1, 5, 3, 2, 4})
            store.query(graph, id(value), 0, content("查询" + value), validation());
        write(path("queries/" + graph + "/invalid.json"), "{".getBytes());
        write(path("queries/" + graph + "/" + id(2) + "/nested.json"), "{".getBytes());
        // 下一页正文损坏不应阻止读取第一页；lookahead只用于判断有无下一页。
        write(path("queries/" + graph + "/" + id(4) + ".json"), "{".getBytes());
        var first = store.queries(graph, null, 3);
        assertEquals(List.of(id(1), id(2), id(3)), first.items().stream().map(QueryAssets.Summary::id).toList());
        assertEquals(id(3), first.nextAfter());
        assertThrows(IOException.class, () -> store.queries(graph, first.nextAfter(), 3));
        var tail = store.queries(graph, id(4), 3);
        assertEquals(List.of(id(5), id(6)), tail.items().stream().map(QueryAssets.Summary::id).toList());
        assertNull(tail.nextAfter());
        assertTrue(store.queries(graph, id(6), 1).items().isEmpty());
    }

    @Test
    void boards_defaultAliasKeepsItsSortedPositionBetweenUuidPages() throws Exception {
        var board = new WorkbenchDocuments.Dashboard("看板", List.of());
        String early = "00000000-0000-4000-8000-000000000001", late = "f0000000-0000-4000-8000-000000000001";
        store.board(graph, early, 0, board);
        store.board(graph, late, 0, board);
        var first = store.boards(graph, null, 1);
        assertEquals(early, first.items().getFirst().id());
        var second = store.boards(graph, first.nextAfter(), 1);
        assertEquals("default", second.items().getFirst().id());
        assertEquals(0, second.items().getFirst().revision());
        var third = store.boards(graph, second.nextAfter(), 1);
        assertEquals(late, third.items().getFirst().id());
        assertNull(third.nextAfter());
        store.dashboard(graph, 0, new WorkbenchDocuments.Dashboard("已保存默认看板", List.of()));
        assertEquals("已保存默认看板", store.boards(graph, early, 1).items().getFirst().title());
        assertTrue(store.boards(graph, late, 1).items().isEmpty());
    }

    @Test
    void history_reusesConfirmedHeadAndRejectsMissingOrMismatchedArchives() throws Exception {
        String selected = id(1);
        for (int revision = 0; revision < 9; revision++)
            store.query(graph, selected, revision, content("修订" + (revision + 1)), validation());
        byte[] current = read(path("queries/" + graph + "/" + selected + ".json"));
        Path history = path("query-history/" + graph + "/" + selected);
        write(history.resolve("10.json"), current);
        assertEquals(List.of(9L, 8L, 7L, 6L, 5L), store.queryHistory(graph, selected, null, 5).items().stream().map(QueryAssets.Summary::revision).toList());
        assertEquals(List.of(4L, 3L, 2L, 1L), store.queryHistory(graph, selected, 5L, 5).items().stream().map(QueryAssets.Summary::revision).toList());
        assertNull(store.query(graph, selected, 10));
        write(history.resolve("3.json"), current);
        assertThrows(IOException.class, () -> store.queryHistory(graph, selected, 4L, 1));
        delete(history.resolve("2.json"));
        assertThrows(IOException.class, () -> store.queryHistory(graph, selected, 3L, 1));
    }

    @Test
    void history_expirationConsumesPageBudget_andDoesNotHideEarlierLiveRevision() throws Exception {
        String selected = id(1);
        for (int revision = 0; revision < 7; revision++) {
            store.query(graph, selected, revision, content("修订" + (revision + 1)), validation());
        }
        var codec = new WorkbenchCodec(json);
        for (int revision = 2; revision <= 5; revision++) {
            var original = store.query(graph, selected, revision);
            var expired = new QueryHistoryRecord.Expiration(1, selected, revision, codec.digest(original),
                    "2026-12-13T00:00:00Z", UUID.randomUUID().toString());
            write(path("query-history/" + graph + "/" + selected + "/" + revision + ".json"),
                    codec.expiredQuery(expired));
        }
        assertThrows(QueryAssets.RevisionExpired.class, () -> store.query(graph, selected, 2));
        assertNull(store.query(graph, selected, 8), "从未提交的修订仍然不存在，不能称为到期");
        var page = store.queryHistory(graph, selected, 6L, 3);
        assertTrue(page.items().isEmpty(), "整页到期也不能额外扫描超过limit个槽位");
        assertEquals(3L, page.nextBefore());
        var tail = store.queryHistory(graph, selected, page.nextBefore(), 3);
        assertEquals(List.of(1L), tail.items().stream().map(QueryAssets.Summary::revision).toList());
        assertNull(tail.nextBefore());
        assertEquals(7, store.query(graph, selected).revision());
        var inventory = store.inventory(graph, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        assertEquals(List.of(7L, 6L, 1L),
                inventory.queries().stream().map(QueryAssets.Revision::revision).toList());
        var queries = new WorkbenchQueryStore(new MetadataDocuments(state, database), codec, null,
                state.resolve(".workbench"));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.sql.SQLTimeoutException.class, () -> queries.visitHistory(
                graph, store.query(graph, selected), 6L, 3, value -> fail("预算耗尽前只有到期槽位"), () -> {
                    if (checks.incrementAndGet() == 3) throw new java.sql.SQLTimeoutException("可控期限耗尽");
                }), "全部到期的扫描也必须检查发布影响分析期限");
        delete(path("query-history/" + graph + "/" + selected + "/4.json"));
        assertThrows(IOException.class, () -> store.queryHistory(graph, selected, 6L, 3),
                "到期凭据被删除之后仍是异常缺失，不能静默跳过");
    }

    WorkbenchService service(SimpleMeterRegistry registry, DataSource source) throws Exception {
        // 仅为门面组装复用已有的计数连接池；不修改生产构造器，也不额外创建数据库池。
        var storage = new MetadataStorage(new MetadataStorage.Properties(MetadataStorage.Mode.FILE, "", "", "", 4, 0, 3000, 1000, 3));
        org.springframework.test.util.ReflectionTestUtils.setField(storage, "database", database);
        var engine = GraphServiceFixture.create(json, state, source, 1, new QueryMetrics(registry, 0),
                TraversalLimits.DEFAULT, ShortestPathLimits.DEFAULT, storage);
        return new WorkbenchService(state, json, engine, storage);
    }

    @Test
    void graphs_nameOrderAndSummaryKeepPublishedDraftAndBothBoardKinds() throws Exception {
        String prefix = graph + "-";
        var draft = WorkbenchStoreTest.draft();
        var board = new WorkbenchDocuments.Dashboard("看板", List.of());
        write(state.resolve(prefix + "a.json"), json.writeValueAsBytes(new MappingStore.Published(3, MappingVersionsTest.schema("a"))));
        store.draft(prefix + "a-b", 0, draft);
        store.draft(prefix + "a-b", 1, draft);
        store.dashboard(prefix + "a0", 0, board);
        store.board(prefix + "b", id(1), 0, board);
        store.draft(prefix + "c", 0, draft);
        store.dashboard(prefix + "c", 0, board);
        write(state.resolve(prefix + "c.json"), json.writeValueAsBytes(new MappingStore.Published(4, MappingVersionsTest.schema("a"))));
        // 无业务正文的锁行、历史和非法/嵌套看板文件都不能变成可浏览图。
        if (database != null) database.transactionIo(List.of(prefix + "empty"), () -> null);
        write(state.resolve(".history/" + prefix + "history/1.json"), "{".getBytes());
        write(path("boards/" + prefix + "invalid/not-a-uuid.json"), "{".getBytes());
        write(path("boards/" + prefix + "nested/" + id(1) + "/nested.json"), "{".getBytes());
        var registry = new SimpleMeterRegistry();
        try {
            var source = mock(DataSource.class);
            var service = service(registry, source);
            var first = service.graphs(prefix, 3);
            assertEquals(List.of(prefix + "a", prefix + "a-b", prefix + "a0"), first.items().stream().map(WorkbenchService.Graph::graph).toList());
            assertEquals(new WorkbenchService.Graph(prefix + "a", 3, 0, null, 0), first.items().get(0));
            assertEquals(new WorkbenchService.Graph(prefix + "a-b", 0, 2, draft.baseVersion(), 0), first.items().get(1));
            assertEquals(new WorkbenchService.Graph(prefix + "a0", 0, 0, null, 1), first.items().get(2));
            assertEquals(prefix + "a0", first.nextAfter());
            var second = service.graphs(first.nextAfter(), 2);
            assertEquals(List.of(prefix + "b", prefix + "c"), second.items().stream().map(WorkbenchService.Graph::graph).toList());
            assertEquals(new WorkbenchService.Graph(prefix + "b", 0, 0, null, 0), second.items().get(0));
            assertEquals(new WorkbenchService.Graph(prefix + "c", 4, 1, draft.baseVersion(), 1), second.items().get(1));
            // 以页尾为游标跳过所有本测试图；残留的空协调行和非当前文档不可返回。
            assertTrue(service.graphs(prefix + "c", 100).items().stream().noneMatch(item -> item.graph().startsWith(prefix)));
            verifyNoInteractions(source);
        } finally {
            registry.close();
        }
    }

    @Test
    void graphs_onlySelectedBodiesAreDecodedAndEverySummaryKindIsValidated() throws Exception {
        String prefix = graph + "-";
        var draft = WorkbenchStoreTest.draft();
        store.draft(prefix + "a", 0, draft);
        Path mapping = state.resolve(prefix + "b.json");
        Path draftPath = path("drafts/" + prefix + "b.json");
        Path boardPath = path("dashboards/" + prefix + "b.json");
        write(mapping, "{".getBytes());
        var registry = new SimpleMeterRegistry();
        try {
            var service = service(registry, mock(DataSource.class));
            assertEquals(prefix + "a", service.graphs(prefix, 1).items().getFirst().graph());
            assertThrows(IOException.class, () -> service.graphs(prefix + "a", 1));
            write(mapping, json.writeValueAsBytes(new MappingStore.Published(2, MappingVersionsTest.schema("a"))));
            write(draftPath, "{".getBytes());
            assertThrows(IOException.class, () -> service.graphs(prefix + "a", 1));
            write(draftPath, json.writeValueAsBytes(new WorkbenchDocuments.Document<>(1, draft)));
            write(boardPath, "{".getBytes());
            assertThrows(IOException.class, () -> service.graphs(prefix + "a", 1));
        } finally {
            registry.close();
        }
    }

    @Test
    void inventory_reusesCompleteRevisionsAndForeignBoardsAndRetainsBudgets() throws Exception {
        for (int revision = 0; revision < 3; revision++)
            store.query(graph, id(1), revision, content("修订" + revision), validation());
        store.query(graph, id(2), 0, content("第二项"), validation());
        // 当前提交点以后的孤立历史不能进入影响清单。
        write(path("query-history/" + graph + "/" + id(1) + "/4.json"), "{".getBytes());
        String foreign = graph + "-foreign";
        var card = new WorkbenchDocuments.Card("a", "跨图", graph, "MATCH (n:V) RETURN n.a", "{}", "table", 6, 320);
        store.dashboard(foreign, 0, new WorkbenchDocuments.Dashboard("跨图默认看板", List.of(card)));
        store.board(foreign, id(3), 0, new WorkbenchDocuments.Dashboard("跨图多看板", List.of(card)));
        store.board(foreign, id(4), 0, new WorkbenchDocuments.Dashboard("无关看板", List.of()));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        var inventory = store.inventory(graph, deadline);
        assertEquals(List.of(3L, 2L, 1L, 1L), inventory.queries().stream().map(QueryAssets.Revision::revision).toList());
        assertEquals(List.of(id(1), id(1), id(1), id(2)), inventory.queries().stream().map(QueryAssets.Revision::id).toList());
        assertTrue(inventory.boards().contains(new PublicationReview.Board(graph, "default", 0, null)));
        assertTrue(inventory.boards().stream().anyMatch(value -> value.graph().equals(foreign) && value.id().equals("default")));
        assertTrue(inventory.boards().stream().anyMatch(value -> value.graph().equals(foreign) && value.id().equals(id(3))));
        assertFalse(inventory.boards().stream().anyMatch(value -> value.graph().equals(foreign) && value.id().equals(id(4))));
        var expectedQueries = List.of(store.query(graph, id(1), 3), store.query(graph, id(1), 2), store.query(graph, id(1), 1), store.query(graph, id(2), 1));
        var expectedBoards = List.of(new PublicationReview.Board(graph, "default", 0, null),
                new PublicationReview.Board(foreign, id(3), 1, store.board(foreign, id(3)).content()),
                new PublicationReview.Board(foreign, "default", 1, store.dashboard(foreign).content()));
        var canonical = com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .enable(com.fasterxml.jackson.databind.MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
        String expectedDigest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(canonical.writeValueAsBytes(Map.of("queries", expectedQueries, "boards", expectedBoards))));
        assertEquals(expectedQueries, inventory.queries());
        assertEquals(expectedBoards, inventory.boards());
        assertEquals(expectedDigest, inventory.digest(), "完整清单的顺序和原规范JSON摘要保持不变");
        assertEquals(inventory.digest(), store.inventory(graph, deadline).digest());
        store.dashboard(foreign, 1, new WorkbenchDocuments.Dashboard("已变化", List.of(card)));
        assertNotEquals(inventory.digest(), store.inventory(graph, deadline).digest());
        if (database == null)
            assertThrows(java.sql.SQLTimeoutException.class, () -> store.inventory(graph, System.nanoTime() - 1));
        else {
            // 共享库事务仍按原合同把SQL超时映射为STORE_BUSY，保留原始原因。
            var failure = assertThrows(org.ontograph.metadata.MetadataFailure.class, () -> store.inventory(graph, System.nanoTime() - 1));
            assertEquals(org.ontograph.metadata.MetadataFailure.Reason.STORE_BUSY, failure.reason());
            assertInstanceOf(java.sql.SQLTimeoutException.class, failure.getCause());
        }
        // 超过资产上限必须失败，不能悄悄截断清单。
        if (database == null) {
            for (int value = 3; value <= 513; value++) {
                // 通过正式写入器生成带身份与摘要的记录。
                store.query(graph, id(value), 0, content("预算" + value), validation());
            }
            assertThrows(Query.ResultLimit.class, () -> store.inventory(graph, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)));
        }
    }

    @Test
    void inventory_historyCrossesPageBoundaryAndRejectsMissingArchives() throws Exception {
        for (int revision = 0; revision < 105; revision++)
            store.query(graph, id(1), revision, content("修订" + revision), validation());
        // 当前修订复用头文档，不要求重复读取同号归档；更旧修订则必须完整存在。
        delete(path("query-history/" + graph + "/" + id(1) + "/105.json"));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        var inventory = store.inventory(graph, deadline);
        assertEquals(java.util.stream.LongStream.iterate(105, value -> value >= 1, value -> value - 1).boxed().toList(),
                inventory.queries().stream().map(QueryAssets.Revision::revision).toList());
        delete(path("query-history/" + graph + "/" + id(1) + "/4.json"));
        assertThrows(IOException.class, () -> store.inventory(graph, deadline));
    }
}
