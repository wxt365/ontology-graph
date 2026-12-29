package org.ontograph.metadata;

import org.ontograph.GraphFixtures;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.file.StandardOpenOption.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.ontograph.metadata.MetadataFailure.Reason.*;

/**
 * 提交点、历史不可变性及跨实例/跨进程写锁，使用真实临时文件系统验证。
 */
public class MappingVersionsTest {
    @TempDir
    Path state;
    private final ObjectMapper json = new ObjectMapper();

    public static Schema schema(String property) {
        return new Schema(Map.of("V", GraphFixtures.mapping("source", "id", null, null, null, null, Map.of(property, "id"))), Map.of());
    }

    public static Connection metadata() throws Exception {
        var db = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(invocation -> {
            var rows = mock(ResultSet.class);
            when(rows.next()).thenReturn(true, false);
            when(rows.getString(1)).thenReturn("id");
            when(rows.getString(2)).thenReturn("bigint");
            return rows;
        });
        return db;
    }

    private Path archive(long version) {
        return state.resolve(".history/example/" + version + ".json");
    }

    private void reason(MetadataFailure.Reason reason, org.junit.jupiter.api.function.Executable call) {
        assertEquals(reason, assertThrows(MetadataFailure.class, call).reason());
    }

    @Test
    void publishAndRollback_versionsRemainMonotonicAndHistoricalSchemasRemainImmutable() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        assertEquals(1, store.publish("example", schema("a"), 0L, db).version());
        byte[] first = Files.readAllBytes(archive(1));
        assertEquals(2, store.publish("example", schema("b"), 1L, db).version());
        assertEquals(3, store.rollback("example", 1, 2, db).version());
        assertEquals(schema("a"), store.current("example").schema());
        assertEquals(schema("b"), store.version("example", 2).schema());
        assertArrayEquals(first, Files.readAllBytes(archive(1)));
        var page = store.versions("example", null, 2);
        assertEquals(3, page.currentVersion());
        assertEquals(List.of(3L, 2L), page.versions());
        assertEquals(2L, page.nextBeforeVersion());
        var last = store.versions("example", page.nextBeforeVersion(), 2);
        assertEquals(List.of(1L), last.versions());
        assertNull(last.nextBeforeVersion());
        assertTrue(store.versions("example", 1L, 2).versions().isEmpty());
        var restarted = new MappingStore(state, json);
        assertEquals(store.current("example"), restarted.current("example"));
        assertEquals(4, restarted.rollback("example", 2, 3, db).version());
        assertEquals(schema("b"), restarted.current("example").schema());
        reason(VERSION_NOT_FOUND, () -> restarted.version("example", 5));
    }

    @Test
    void legacyCurrentWithoutHistory_isAvailableAndArchivedOnFirstNewCommit() throws Exception {
        var legacy = new MappingStore.Published(7, schema("old"));
        Files.write(state.resolve("example.json"), json.writeValueAsBytes(legacy));
        var store = new MappingStore(state, json);
        assertEquals(legacy, store.version("example", 7));
        assertEquals(List.of(7L), store.versions("example", null, 20).versions());
        reason(VERSION_NOT_FOUND, () -> store.version("example", 6));
        assertFalse(Files.exists(state.resolve(".history")), "读取不触发迁移写入");
        assertEquals(8, store.publish("example", schema("new"), 7L, metadata()).version());
        assertEquals(legacy, store.version("example", 7));
        assertEquals(List.of(8L, 7L), store.versions("example", null, 20).versions());
    }

    @Test
    void publish_preCommitWriteFailure_hidesOrphanAndNextAttemptReplacesIt() throws Exception {
        var stable = new MappingStore(state, json);
        var db = metadata();
        stable.publish("example", schema("a"), db);
        byte[] current = Files.readAllBytes(state.resolve("example.json"));
        var failed = new MappingStore(state, json, (path, content) -> {
            if (path.equals(state.resolve("example.json"))) throw new IOException("模拟当前文件提交前失败");
            MappingStore.writeAtomically(path, content);
        });
        assertThrows(IOException.class, () -> failed.publish("example", schema("orphan"), 1L, db));
        assertTrue(Files.exists(archive(2)));
        assertArrayEquals(current, Files.readAllBytes(state.resolve("example.json")));
        assertEquals(List.of(1L), stable.versions("example", null, 20).versions());
        reason(VERSION_NOT_FOUND, () -> stable.version("example", 2));
        reason(VERSION_NOT_FOUND, () -> stable.rollback("example", 2, 1, db));
        assertEquals(2, stable.publish("example", schema("committed"), 1L, db).version());
        assertEquals(schema("committed"), stable.version("example", 2).schema());
        assertEquals(schema("a"), stable.version("example", 1).schema());
    }

    @Test
    void publish_postCommitAcknowledgmentFailure_isResolvedByReadAndVersionPrecondition() throws Exception {
        var stable = new MappingStore(state, json);
        var db = metadata();
        stable.publish("example", schema("a"), db);
        var failed = new MappingStore(state, json, (path, content) -> {
            MappingStore.writeAtomically(path, content);
            if (path.equals(state.resolve("example.json"))) throw new IOException("模拟提交后响应失败");
        });
        assertThrows(IOException.class, () -> failed.publish("example", schema("b"), 1L, db));
        assertEquals(2, stable.current("example").version());
        assertEquals(schema("b"), stable.current("example").schema());
        reason(VERSION_CONFLICT, () -> stable.publish("example", schema("b"), 1L, db));
        assertEquals(List.of(2L, 1L), stable.versions("example", null, 20).versions());
    }

    @Test
    void rollback_dorisMetadataFailure_keepsBothCurrentAndCommittedHistory() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        store.publish("example", schema("a"), db);
        store.publish("example", schema("b"), db);
        byte[] current = Files.readAllBytes(state.resolve("example.json"));
        var broken = mock(Connection.class);
        when(broken.prepareStatement(anyString())).thenThrow(new SQLException("源表已不可读取"));
        assertThrows(SQLException.class, () -> store.rollback("example", 1, 2, broken));
        assertArrayEquals(current, Files.readAllBytes(state.resolve("example.json")));
        assertEquals(List.of(2L, 1L), store.versions("example", null, 20).versions());
        assertFalse(Files.exists(archive(3)));
    }

    @Test
    void invalidVersionAndOverflow_failBeforeDorisAndPreserveFiles() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        reason(GRAPH_NOT_FOUND, () -> store.versions("missing", null, 20));
        reason(GRAPH_NOT_FOUND, () -> store.rollback("missing", 1, 1, db));
        reason(VERSION_CONFLICT, () -> store.publish("example", schema("a"), 1L, db));
        for (long value : List.of(-1L, 0L)) {
            assertThrows(IllegalArgumentException.class, () -> store.version("example", value));
            assertThrows(IllegalArgumentException.class, () -> store.rollback("example", 1, value, db));
        }
        for (int size : List.of(0, 101))
            assertThrows(IllegalArgumentException.class, () -> store.versions("example", null, size));
        assertThrows(IllegalArgumentException.class, () -> store.publish("../outside", schema("a"), db));
        Files.write(state.resolve("example.json"), json.writeValueAsBytes(new MappingStore.Published(Long.MAX_VALUE, schema("a"))));
        assertThrows(IOException.class, () -> store.publish("example", schema("b"), db));
        verifyNoInteractions(db);
    }

    @Test
    void corruptedHistoryAndCurrent_disallowRollbackInsteadOfSilentlyInventingVersion() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        store.publish("example", schema("a"), db);
        store.publish("example", schema("b"), db);
        byte[] current = Files.readAllBytes(state.resolve("example.json"));
        for (String invalid : List.of("{", "{}", json.writeValueAsString(new MappingStore.Published(2, schema("a"))))) {
            Files.writeString(archive(1), invalid);
            assertThrows(IOException.class, () -> store.version("example", 1));
            assertThrows(IOException.class, () -> store.versions("example", null, 20));
            assertThrows(IOException.class, () -> store.rollback("example", 1, 2, db));
            assertArrayEquals(current, Files.readAllBytes(state.resolve("example.json")));
        }
        String valid = json.writeValueAsString(new MappingStore.Published(2, schema("b")));
        for (String version : List.of("\"2\"", "2.5", "true")) {
            Files.writeString(state.resolve("example.json"), valid.replace("\"version\":2", "\"version\":" + version));
            assertThrows(IOException.class, () -> store.current("example"));
        }
    }

    @Test
    void currentArchiveDisagreement_rejectsNextCommitAndLeavesEvidence() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        store.publish("example", schema("a"), db);
        Files.write(archive(1), json.writeValueAsBytes(new MappingStore.Published(1, schema("tampered"))));
        assertThrows(IOException.class, () -> store.publish("example", schema("b"), db));
        assertEquals(schema("a"), store.current("example").schema());
        assertFalse(Files.exists(archive(2)));
    }

    @Test
    void concurrentStores_serializeWritersButReadersKeepOldCommittedSnapshot() throws Exception {
        var stable = new MappingStore(state, json);
        stable.publish("example", schema("a"), metadata());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pendingStore = new MappingStore(state, json, (path, bytes) -> {
            if (path.equals(state.resolve("example.json"))) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("测试等待超时");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            MappingStore.writeAtomically(path, bytes);
        });
        var db = metadata();
        var other = metadata();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var pending = executor.submit(() -> pendingStore.publish("example", schema("b"), 1L, db));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                reason(STORE_BUSY, () -> stable.publish("example", schema("c"), 1L, other));
                verifyNoInteractions(other);
                assertEquals(schema("a"), stable.current("example").schema());
                assertEquals(List.of(1L), stable.versions("example", null, 20).versions());
                release.countDown();
                assertEquals(2, pending.get(5, TimeUnit.SECONDS).version());
                reason(VERSION_CONFLICT, () -> stable.publish("example", schema("c"), 1L, other));
                verifyNoInteractions(other);
                assertEquals(schema("b"), stable.current("example").schema());
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void fileLock_otherJvmBlocksCommitAndProcessDeathReleasesLock() throws Exception {
        var store = new MappingStore(state, json);
        var db = metadata();
        store.publish("example", schema("a"), db);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var process = new ProcessBuilder(java, "-cp", classpath, LockProbe.class.getName(), state.toString()).redirectErrorStream(true).start();
        try (var executor = Executors.newSingleThreadExecutor(); var output = process.inputReader()) {
            try {
                assertEquals("LOCKED", executor.submit((Callable<String>) output::readLine).get(5, TimeUnit.SECONDS));
                clearInvocations(db);
                reason(STORE_BUSY, () -> store.publish("example", schema("b"), 1L, db));
                verifyNoInteractions(db);
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                assertNotEquals(0, process.exitValue());
                assertEquals(2, store.publish("example", schema("b"), 1L, db).version());
            } finally {
                process.destroyForcibly();
            }
        } finally {
            process.destroyForcibly();
        }
    }

    public static class LockProbe {
        public static void main(String[] args) throws Exception {
            try (var channel = FileChannel.open(Path.of(args[0]).resolve(".metadata.lock"), CREATE, WRITE); var lock = channel.lock()) {
                System.out.println("LOCKED");
                System.out.flush();
                System.in.read();
            }
        }
    }
}
