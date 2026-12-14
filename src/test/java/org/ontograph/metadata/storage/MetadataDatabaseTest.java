package org.ontograph.metadata.storage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.metadata.MetadataFailure;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class MetadataDatabaseTest {
    MetadataTestSupport support;
    String graph;

    @BeforeEach
    void open() {
        support = new MetadataTestSupport();
        graph = MetadataTestSupport.graph();
    }

    @AfterEach
    void close() {
        support.close();
    }

    byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void transaction_nestedFailureRollsBackAllDocumentsAndLockRows() throws Exception {
        var db = support.database;
        assertThrows(IOException.class, () -> db.transactionIo(Set.of(graph), () -> {
            db.write(graph, graph + ".json", bytes("完整中文"));
            try {
                db.transactionIo(Set.of(graph), () -> {
                    throw new IOException("中断");
                });
            } catch (IOException ignored) {
            }
            return null;
        }));
        assertNull(db.read(graph + ".json", 100));
        db.transactionIo(Set.of(graph), () -> {
            db.write(graph, graph + ".json", bytes("恢复"));
            return null;
        });
        assertArrayEquals(bytes("恢复"), db.read(graph + ".json", 100));
        assertThrows(IllegalStateException.class, () -> db.write(graph, graph + ".json", bytes("缺少锁")));
        assertThrows(IllegalArgumentException.class, () -> db.transactionIo(Set.of(graph), () -> {
            db.write(graph, "other.json", bytes("错误归属"));
            return null;
        }));
    }

    @Test
    void document_binaryDigestLimitsAndKeyBoundariesAreEnforced() throws Exception {
        var db = support.database;
        for (String key : List.of("../escape", "/root", "a/../b", "a/./b", "a//b", "中文.json"))
            assertThrows(IllegalArgumentException.class, () -> db.read(key, 100));
        assertThrows(IllegalArgumentException.class, () -> db.read(null, 100));
        byte[] value = new byte[]{0, 1, -1, 0, 127};
        db.transactionIo(Set.of(graph), () -> {
            db.write(graph, graph + ".json", value);
            return null;
        });
        assertArrayEquals(value, db.read(graph + ".json", 5));
        assertThrows(IOException.class, () -> db.read(graph + ".json", 4));
        try (var connection = support.pool.getConnection(); var stmt = connection.prepareStatement("UPDATE og_metadata_document SET content_hash=? WHERE document_key=?")) {
            stmt.setString(1, "0".repeat(64));
            stmt.setString(2, graph + ".json");
            stmt.executeUpdate();
        }
        assertThrows(IOException.class, () -> db.read(graph + ".json", 5));
    }

    @Test
    void documents_relativeKeysAndBatchDoNotCreateHostState(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var ghost = root.resolve("must-not-exist");
        var documents = new MetadataDocuments(ghost, support.database);
        var key = new DocumentKey(graph + ".json");
        documents.transactionIo(Set.of(graph), () -> {
            documents.write(key, new byte[]{0, -1, 2});
            return null;
        });
        assertArrayEquals(new byte[]{0, -1, 2}, documents.read(key, 3));
        assertArrayEquals(new byte[]{0, -1, 2}, documents.readBatch(List.of(key), 3).get(key));
        documents.createDirectories(new DocumentKey(".history/" + graph));
        assertTrue(documents.shared());
        assertFalse(java.nio.file.Files.exists(ghost));
    }

    @Test
    void children_virtualFoldersUseBinaryExclusivePaginationWithoutPayload() throws Exception {
        var db = support.database;
        String prefix = ".workbench/models/" + graph;
        db.transactionIo(Set.of(graph), () -> {
            for (String name : List.of("a.json", "a-1.json", "a0.json", "b.json"))
                db.write(graph, prefix + "/" + name, bytes("{}"));
            return null;
        });
        assertEquals(List.of("a-1.json", "a.json"), db.children(prefix, null, 2));
        assertEquals(List.of("a0.json", "b.json"), db.children(prefix, "a.json", 2));
        assertEquals(List.of(graph), db.children(".workbench/models", graph.substring(0, graph.length() - 1), 1));
        assertTrue(db.children(prefix, "z", 2).isEmpty());
    }

    @Test
    void commit_responseLossDoesNotReplayAndOtherNodeReadsCommittedBytes() throws Exception {
        var raw = support.pool.getConnection();
        var connection = mock(Connection.class, org.mockito.AdditionalAnswers.delegatesTo(raw));
        var source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(connection);
        doAnswer(call -> {
            raw.commit();
            throw new SQLException("模拟提交响应丢失", "08006");
        }).when(connection).commit();
        var uncertain = new MetadataDatabase(source, System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:") ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL, 3);
        var error = assertThrows(MetadataFailure.class, () -> uncertain.transactionIo(Set.of(graph), () -> {
            uncertain.write(graph, graph + ".json", bytes("已提交"));
            return null;
        }));
        assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, error.reason());
        verify(connection, times(1)).commit();
        assertArrayEquals(bytes("已提交"), support.database.read(graph + ".json", 100));
    }

    @Test
    void process_uncommittedBytesStayInvisibleAndInterruptedTransactionLeavesNothing() throws Exception {
        for (boolean commit : List.of(true, false)) {
            String selected = MetadataTestSupport.graph();
            var builder = new ProcessBuilder(javaExecutable(), "-cp", System.getProperty("surefire.test.class.path"), MetadataProcessWorker.class.getName());
            builder.environment().put("GRAPH_TEST_METADATA_GRAPH", selected);
            builder.redirectErrorStream(true);
            var child = builder.start();
            try {
                try (var reader = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                    var ready = CompletableFuture.supplyAsync(() -> {
                        try {
                            String line;
                            while ((line = reader.readLine()) != null)
                                if (line.equals("METADATA_UNCOMMITTED")) return true;
                            return false;
                        } catch (IOException error) {
                            throw new UncheckedIOException(error);
                        }
                    });
                    assertTrue(ready.get(15, TimeUnit.SECONDS));
                    assertNull(support.database.read(selected + ".json", 100));
                    if (commit) {
                        child.getOutputStream().write('c');
                        child.getOutputStream().flush();
                    } else child.destroyForcibly();
                    assertTrue(child.waitFor(15, TimeUnit.SECONDS));
                    if (commit) {
                        assertEquals(0, child.exitValue());
                        assertArrayEquals(bytes("新版本"), support.database.read(selected + ".json", 100));
                    } else assertNull(support.database.read(selected + ".json", 100));
                }
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        }
    }

    private static String javaExecutable() {
        return java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    @Test
    void graphLock_secondInstanceWaitsAndDisjointGraphStillCommits() throws Exception {
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var first = executor.submit(() -> support.database.transactionIo(Set.of(graph), () -> {
                locked.countDown();
                try {
                    if (!release.await(2, TimeUnit.SECONDS)) throw new IOException("等待释放超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                return null;
            }));
            assertTrue(locked.await(2, TimeUnit.SECONDS));
            String other = MetadataTestSupport.graph();
            second.database.transactionIo(Set.of(other), () -> {
                second.database.write(other, other + ".json", bytes("独立图"));
                return null;
            });
            var waiting = executor.submit(() -> second.database.transactionIo(Set.of(graph), () -> {
                second.database.write(graph, graph + ".json", bytes("后继"));
                return null;
            }));
            assertThrows(TimeoutException.class, () -> waiting.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            first.get(3, TimeUnit.SECONDS);
            waiting.get(3, TimeUnit.SECONDS);
            assertArrayEquals(bytes("后继"), support.database.read(graph + ".json", 100));
        }
    }

    @Test
    void graphLock_waitBudgetFailsAndPoolRemainsUsable() throws Exception {
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var holder = executor.submit(() -> support.database.transactionIo(Set.of(graph), () -> {
                locked.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("释放等待超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                return null;
            }));
            try {
                assertTrue(locked.await(2, TimeUnit.SECONDS));
                var bounded = new MetadataDatabase(second.pool, System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:") ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL, 1);
                var error = assertThrows(MetadataFailure.class, () -> bounded.transactionIo(Set.of(graph), () -> true));
                assertEquals(MetadataFailure.Reason.STORE_BUSY, error.reason());
            } finally {
                release.countDown();
            }
            holder.get(3, TimeUnit.SECONDS);
            second.database.transactionIo(Set.of(graph), () -> {
                second.database.write(graph, graph + ".json", bytes("超时后恢复"));
                return null;
            });
            assertArrayEquals(bytes("超时后恢复"), support.database.read(graph + ".json", 100));
        }
    }
}
