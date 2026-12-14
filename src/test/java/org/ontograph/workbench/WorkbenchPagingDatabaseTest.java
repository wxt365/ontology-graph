package org.ontograph.workbench;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataDocuments;
import org.ontograph.metadata.storage.MetadataTestSupport;
import org.ontograph.metadata.MappingStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 真PG/MySQL查询，代理仅统计应用SELECT和返回行数，不替换数据库执行。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class WorkbenchPagingDatabaseTest extends WorkbenchPagingContract {
    MetadataTestSupport support;
    final List<Read> reads = new ArrayList<>();
    MetadataDatabase.IoWork<?> afterHead;

    record Read(String sql, AtomicInteger rows, List<String> parameters) {
    }

    @Override
    MetadataDatabase openDatabase() {
        support = new MetadataTestSupport();
        var source = mock(DataSource.class);
        try {
            when(source.getConnection()).thenAnswer(call -> counted(support.pool.getConnection()));
        } catch (java.sql.SQLException error) {
            throw new IllegalStateException(error);
        }
        var dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL;
        return new MetadataDatabase(source, dialect, 3);
    }

    @AfterEach
    void close() throws Exception {
        if (support == null) return;
        try (var db = support.pool.getConnection()) {
            // 清除本用例创建的全部图，特别是故意损坏的文档，避免污染其他用例的全局看板扫描。
            for (String table : List.of("og_metadata_document", "og_metadata_graph")) {
                try (var stmt = db.prepareStatement("DELETE FROM " + table + " WHERE graph_name=? OR graph_name LIKE ?")) {
                    stmt.setString(1, graph);
                    stmt.setString(2, graph + "-%");
                    stmt.executeUpdate();
                }
            }
        } finally {
            support.close();
        }
    }

    static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    Connection counted(Connection connection) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            Object result = invoke(method, connection, args);
            if (method.getName().equals("prepareStatement") && args[0] instanceof String sql)
                return statement((PreparedStatement) result, sql);
            return result;
        });
    }

    PreparedStatement statement(PreparedStatement statement, String sql) {
        var parameters = new java.util.TreeMap<Integer, String>();
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
            Object result = invoke(method, statement, args);
            if (method.getName().equals("setString")) parameters.put((Integer) args[0], (String) args[1]);
            if (!method.getName().equals("executeQuery")) return result;
            var read = new Read(sql, new AtomicInteger(), List.copyOf(parameters.values()));
            reads.add(read);
            var rows = (ResultSet) result;
            return Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (ignored, operation, values) -> {
                Object value = invoke(operation, rows, values);
                if (operation.getName().equals("next") && Boolean.TRUE.equals(value)) read.rows().incrementAndGet();
                if (operation.getName().equals("close") && afterHead != null && sql.startsWith("SELECT content_hash,payload")) {
                    var callback = afterHead;
                    afterHead = null;
                    callback.run();
                }
                return value;
            });
        });
    }

    @Override
    void removeDatabaseDocument(String key) throws Exception {
        try (var db = support.pool.getConnection(); var stmt = db.prepareStatement("DELETE FROM og_metadata_document WHERE document_key=?")) {
            stmt.setString(1, key);
            stmt.executeUpdate();
        }
    }

    void seed(int from, int to) throws Exception {
        for (int first = from; first <= to; first += 16) {
            int begin = first, end = Math.min(first + 15, to);
            database.transactionIo(List.of(graph), () -> {
                for (int value = begin; value <= end; value++)
                    store.query(graph, id(value), 0, content("查询" + value), validation());
                return null;
            });
        }
    }

    void assertPageCost(int total) throws Exception {
        reads.clear();
        long started = System.nanoTime();
        var page = store.queries(graph, null, 5);
        long elapsed = System.nanoTime() - started;
        assertEquals(List.of(id(1), id(2), id(3), id(4), id(5)), page.items().stream().map(QueryAssets.Summary::id).toList());
        assertEquals(id(5), page.nextAfter());
        assertEquals(3, reads.size(), "总资产数" + total + "不能改变5项页的文档SELECT数");
        assertEquals(List.of(6, 4, 1), reads.stream().map(read -> read.rows().get()).toList());
        assertTrue(reads.getFirst().sql().contains("ORDER BY document_key LIMIT ?"));
        assertFalse(reads.getFirst().sql().contains("payload"));
        assertTrue(reads.subList(1, reads.size()).stream().allMatch(read -> read.sql().contains("document_key IN (")));
        assertEquals(0, support.pool.getHikariPoolMXBean().getActiveConnections());
        System.out.printf(java.util.Locale.ROOT, "METADATA_PAGE_SAMPLE total=%d page=5 selects=%d returnedRows=11 elapsedMicros=%d activeConnections=0%n",
                total, reads.size(), elapsed / 1000);
    }

    @Test
    void page_sqlAndReturnedRowsDependOnPageSizeInsteadOfTotalAssetCount() throws Exception {
        seed(1, 32);
        assertPageCost(32);
        seed(33, 256);
        assertPageCost(256);
        reads.clear();
        assertTrue(store.queries(graph, id(256), 5).items().isEmpty());
        assertEquals(1, reads.size());
        assertEquals(0, reads.getFirst().rows().get());
    }

    @Test
    void history_readsHeadOnceAndIgnoresConcurrentNewHeadAndFutureArchive() throws Exception {
        String selected = id(1);
        for (int revision = 0; revision < 12; revision++)
            store.query(graph, selected, revision, content("修订" + (revision + 1)), validation());
        var other = new WorkbenchStore(state.resolve("other"), json, support.database);
        afterHead = () -> other.query(graph, selected, 12, content("并发新修订"), validation());
        reads.clear();
        long started = System.nanoTime();
        var page = store.queryHistory(graph, selected, null, 12);
        long elapsed = System.nanoTime() - started;
        assertEquals(12, page.items().size());
        assertEquals(12, page.items().getFirst().revision());
        assertEquals(1, page.items().getLast().revision());
        assertNull(page.nextBefore());
        assertEquals(4, reads.size(), "12项历史应只读一次当前头及三批历史正文");
        assertEquals(1, reads.stream().filter(read -> read.sql().startsWith("SELECT content_hash,payload")).count());
        assertEquals(12, reads.stream().mapToInt(read -> read.rows().get()).sum());
        assertEquals(13, other.query(graph, selected).revision());
        assertEquals(0, support.pool.getHikariPoolMXBean().getActiveConnections());
        System.out.printf(java.util.Locale.ROOT, "METADATA_HISTORY_SAMPLE page=12 selects=%d returnedRows=12 elapsedMicros=%d activeConnections=0%n",
                reads.size(), elapsed / 1000);
    }

    @Test
    void batch_missingDigestMismatchAndLimitsKeepResourcesClosedWithoutPartialSuccess() throws Exception {
        var documents = new MetadataDocuments(state, database);
        var first = path("queries/" + graph + "/" + id(1) + ".json");
        var second = path("queries/" + graph + "/" + id(2) + ".json");
        write(first, "中文正文".getBytes(StandardCharsets.UTF_8));
        var values = documents.readAll(List.of(first, second), 100);
        assertArrayEquals("中文正文".getBytes(StandardCharsets.UTF_8), values.get(first));
        assertFalse(values.containsKey(second));
        assertThrows(IllegalArgumentException.class, () -> documents.readAll(List.of(first, second), 8 * 1024 * 1024));
        assertThrows(IllegalArgumentException.class, () -> documents.readAll(List.of(state.resolve("../outside")), 100));
        assertThrows(IOException.class, () -> documents.readAll(List.of(first), 1));
        try (var db = support.pool.getConnection(); var stmt = db.prepareStatement("UPDATE og_metadata_document SET content_hash=? WHERE document_key=?")) {
            stmt.setString(1, "0".repeat(64));
            stmt.setString(2, documents.key(first));
            stmt.executeUpdate();
        }
        assertThrows(IOException.class, () -> documents.readAll(List.of(first, second), 100));
        assertEquals(0, support.pool.getHikariPoolMXBean().getActiveConnections());
    }

    void seedGraphs(int from, int to) throws Exception {
        var draft = WorkbenchStoreTest.draft();
        byte[] mapping = json.writeValueAsBytes(new MappingStore.Published(7, org.ontograph.metadata.MappingVersionsTest.schema("a")));
        byte[] draftBytes = json.writeValueAsBytes(new WorkbenchDocuments.Document<>(3, draft));
        byte[] board = json.writeValueAsBytes(new WorkbenchDocuments.Document<>(2, new WorkbenchDocuments.Dashboard("看板", List.of())));
        for (int value = from; value <= to; value++) {
            String name = graph + "-g" + String.format(java.util.Locale.ROOT, "%04d", value);
            database.transactionIo(List.of(name), () -> {
                database.write(name, name + ".json", mapping);
                database.write(name, ".workbench/drafts/" + name + ".json", draftBytes);
                database.write(name, ".workbench/dashboards/" + name + ".json", board);
                return null;
            });
        }
    }

    @Test
    void graphs_sqlAndReturnedRowsStayBoundedWhenCatalogGrows() throws Exception {
        var registry = new SimpleMeterRegistry();
        try {
            var source = mock(DataSource.class);
            var service = service(registry, source);
            seedGraphs(1, 32);
            for (int total : new int[]{32, 256}) {
                if (total == 256) seedGraphs(33, 256);
                reads.clear();
                long started = System.nanoTime();
                var page = service.graphs(graph + "-g", 5);
                long elapsed = System.nanoTime() - started;
                assertEquals(5, page.items().size());
                assertEquals(graph + "-g0001", page.items().getFirst().graph());
                assertEquals(graph + "-g0005", page.nextAfter());
                assertTrue(page.items().stream().allMatch(item -> item.publishedVersion() == 7 && item.draftRevision() == 3 && item.dashboardRevision() == 2));
                assertEquals(7, reads.size(), "5张图应为两次名称查询、三批映射及两批草稿/默认看板");
                assertEquals(List.of(6, 6, 2, 2, 1, 8, 2), reads.stream().map(read -> read.rows().get()).toList());
                assertTrue(reads.subList(0, 2).stream().allMatch(read -> read.sql().contains("ORDER BY g.graph_name LIMIT ?") && !read.sql().contains("payload")));
                assertTrue(reads.subList(2, 7).stream().allMatch(read -> read.sql().contains("document_key IN (")));
                assertEquals(0, support.pool.getHikariPoolMXBean().getActiveConnections());
                System.out.printf(java.util.Locale.ROOT, "METADATA_GRAPH_SAMPLE total=%d page=5 selects=7 returnedRows=27 elapsedMicros=%d activeConnections=0%n", total, elapsed / 1000);
            }
            verifyNoInteractions(source);
        } finally {
            registry.close();
        }
    }

    @Test
    void inventory_readsEachBodyOnceAndDoesNotPointReadSummariesAgain() throws Exception {
        for (int revision = 0; revision < 12; revision++)
            store.query(graph, id(1), revision, content("修订" + revision), validation());
        String foreign = graph + "-foreign";
        var card = new WorkbenchDocuments.Card("a", "跨图", graph, "MATCH (n:V) RETURN n.a", "{}", "table", 6, 320);
        var board = new WorkbenchDocuments.Dashboard("跨图看板", List.of(card));
        store.dashboard(foreign, 0, board);
        store.board(foreign, id(2), 0, board);
        reads.clear();
        long started = System.nanoTime();
        var inventory = store.inventory(graph, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        long elapsed = System.nanoTime() - started;
        assertEquals(12, inventory.queries().size());
        assertEquals(3, inventory.boards().size());
        var allBodies = reads.stream().filter(read -> read.sql().contains("payload")).toList();
        assertTrue(allBodies.stream().allMatch(read -> read.sql().contains("document_key IN (")));
        var bodies = allBodies.stream().filter(read -> read.parameters().stream()
                .anyMatch(key -> List.of(graph, foreign).contains(MetadataDocuments.graphKey(key)))).toList();
        assertEquals(6, bodies.size(), "当前头一批、历史三批、两个看板所属图各一批");
        assertTrue(bodies.stream().allMatch(read -> read.sql().contains("document_key IN (")));
        assertEquals(14, bodies.stream().mapToInt(read -> read.rows().get()).sum(), "12个修订和两份实际看板正文各读取一次");
        assertFalse(reads.stream().anyMatch(read -> read.sql().startsWith("SELECT child")), "影响清单不能退回虚拟目录全量聚合");
        assertEquals(0, support.pool.getHikariPoolMXBean().getActiveConnections());
        System.out.printf(java.util.Locale.ROOT, "METADATA_INVENTORY_SAMPLE revisions=12 relatedBoards=3 targetBodySelects=6 targetReturnedBodies=14 elapsedMicros=%d activeConnections=0%n", elapsed / 1000);
    }
}
