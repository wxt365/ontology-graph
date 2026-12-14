package org.ontograph.metadata;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 用提交点与持久化历史证明幂等结果，不能凭预写索引或当前版本推测成功。
 */
class MappingPublicationsTest {
    @TempDir
    Path state;
    final ObjectMapper json = new ObjectMapper();
    final String id = "00000000-0000-4000-8000-000000000001";

    SchemaPublication request(long base) {
        return new SchemaPublication(id, "a".repeat(64), base);
    }

    Schema schema(String name) {
        return MappingVersionsTest.schema(name);
    }

    Path index() {
        return state.resolve(".publications/example/" + id + ".json");
    }

    @Test
    void retry_afterNewerLegacyAndWorkbenchCommits_returnsOriginalVersionWithoutDoris() throws Exception {
        var store = new MappingStore(state, json);
        var db = MappingVersionsTest.metadata();
        var first = store.publishModel("example", schema("a"), request(0), db);
        store.publish("example", schema("legacy"), 1L, db);
        store.publishModel("example", schema("new"), new SchemaPublication("00000000-0000-4000-8000-000000000002", "b".repeat(64), 2), db);
        clearInvocations(db);
        var reopened = new MappingStore(state, json);
        assertEquals(first, reopened.publishModel("example", schema("a"), request(0), db));
        assertEquals(first, reopened.committedPublication("example", schema("a"), request(0)));
        assertEquals(1, reopened.publication("example", id).version());
        assertEquals("COMMITTED", reopened.publication("example", id).status());
        assertEquals(3, reopened.current("example").version());
        verifyNoInteractions(db);
        // 同一个 UUID 的命名空间按图隔离。
        assertEquals(1, reopened.publishModel("other", schema("a"), request(0), MappingVersionsTest.metadata()).version());
    }

    @Test
    void retry_keyReusedWithOtherRevisionBaseOrSchema_conflictsWithoutWrites() throws Exception {
        var store = new MappingStore(state, json);
        var db = MappingVersionsTest.metadata();
        store.publishModel("example", schema("a"), request(0), db);
        byte[] bytes = Files.readAllBytes(state.resolve("example.json"));
        clearInvocations(db);
        for (var publication : List.of(new SchemaPublication(id, "b".repeat(64), 0), request(1)))
            assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, assertThrows(MetadataFailure.class, () -> store.publishModel("example", schema("a"), publication, db)).reason());
        assertThrows(MetadataFailure.class, () -> store.publishModel("example", schema("changed"), request(0), db));
        assertArrayEquals(bytes, Files.readAllBytes(state.resolve("example.json")));
        verifyNoInteractions(db);
    }

    @Test
    void publish_failureBeforeCommit_leavesPreparedRecordAndCannotClaimReplacedFutureVersion() throws Exception {
        var stable = new MappingStore(state, json);
        var db = MappingVersionsTest.metadata();
        var failing = new MappingStore(state, json, (path, bytes) -> {
            if (path.equals(state.resolve("example.json"))) throw new IOException("提交前中断");
            MappingStore.writeAtomically(path, bytes);
        });
        assertThrows(IOException.class, () -> failing.publishModel("example", schema("a"), request(0), db));
        assertEquals("PREPARED", stable.publication("example", id).status());
        assertNull(stable.publication("example", id).version());
        assertThrows(MetadataFailure.class, () -> stable.version("example", 1));
        stable.publish("example", schema("legacy"), 0L, db);
        clearInvocations(db);
        assertEquals("PREPARED", stable.publication("example", id).status());
        assertEquals(MetadataFailure.Reason.VERSION_CONFLICT, assertThrows(MetadataFailure.class, () -> stable.publishModel("example", schema("a"), request(0), db)).reason());
        verifyNoInteractions(db);
        assertEquals(schema("legacy"), stable.current("example").schema());
    }

    @Test
    void publish_acknowledgementFailsAfterCommit_restartAndRetryFindOriginalVersion() throws Exception {
        var db = MappingVersionsTest.metadata();
        var failing = new MappingStore(state, json, (path, bytes) -> {
            MappingStore.writeAtomically(path, bytes);
            if (path.equals(state.resolve("example.json"))) throw new IOException("提交成功但响应丢失");
        });
        assertThrows(IOException.class, () -> failing.publishModel("example", schema("a"), request(0), db));
        clearInvocations(db);
        var reopened = new MappingStore(state, json);
        assertEquals("COMMITTED", reopened.publication("example", id).status());
        assertEquals(1, reopened.publishModel("example", schema("a"), request(0), db).version());
        verifyNoInteractions(db);
    }

    @Test
    void publish_dorisValidationFails_sameImmutableRequestCanBeRetried() throws Exception {
        var store = new MappingStore(state, json);
        var broken = mock(Connection.class);
        when(broken.prepareStatement(anyString())).thenThrow(new SQLException("metadata down"));
        assertThrows(SQLException.class, () -> store.publishModel("example", schema("a"), request(0), broken));
        assertEquals("PREPARED", store.publication("example", id).status());
        assertNull(store.current("example"));
        assertEquals(1, store.publishModel("example", schema("a"), request(0), MappingVersionsTest.metadata()).version());
    }

    @Test
    void read_corruptedOrMismatchedIndexAndHistory_failRatherThanGuessSuccess() throws Exception {
        var store = new MappingStore(state, json);
        store.publishModel("example", schema("a"), request(0), MappingVersionsTest.metadata());
        byte[] original = Files.readAllBytes(index());
        for (String invalid : List.of("{", "null", json.writeValueAsString(new MappingStore.Published(1, schema("a"))),
                json.writeValueAsString(new MappingStore.Published(1, schema("different"), request(0))))) {
            Files.writeString(index(), invalid);
            assertThrows(IOException.class, () -> store.publication("example", id));
        }
        Files.write(index(), original);
        store.publish("example", schema("later"), 1L, MappingVersionsTest.metadata());
        Files.delete(state.resolve(".history/example/1.json"));
        assertThrows(IOException.class, () -> store.publication("example", id));
    }

    @Test
    void concurrentRetry_doesNotExposeInFlightArchiveOrCreateDuplicateVersion() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pending = new MappingStore(state, json, (path, bytes) -> {
            if (path.equals(state.resolve("example.json"))) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            MappingStore.writeAtomically(path, bytes);
        });
        var reader = new MappingStore(state, json);
        var db = MappingVersionsTest.metadata();
        var other = MappingVersionsTest.metadata();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var future = executor.submit(() -> pending.publishModel("example", schema("a"), request(0), db));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals("PREPARED", reader.publication("example", id).status());
                assertEquals(MetadataFailure.Reason.STORE_BUSY, assertThrows(MetadataFailure.class, () -> reader.publishModel("example", schema("a"), request(0), other)).reason());
            } finally {
                release.countDown();
            }
            assertEquals(1, future.get(5, TimeUnit.SECONDS).version());
            assertEquals(1, reader.publishModel("example", schema("a"), request(0), other).version());
            verifyNoInteractions(other);
        }
    }
}
