package org.ontograph.metadata;

import org.ontograph.GraphFixtures;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MappingStoreTest {
    @TempDir
    Path state;

    @Test
    void schema_sourceMapsMutated_publishedSnapshotStaysImmutable() {
        var properties = new LinkedHashMap<>(Map.of("id", "id"));
        var mapping = GraphFixtures.mapping("people", "id", null, null, null, null, properties);
        var vertices = new LinkedHashMap<>(Map.of("Person", mapping));
        var edges = new LinkedHashMap<String, Schema.Mapping>();
        var schema = Schema.validate(new Schema(vertices, edges));
        properties.clear();
        vertices.clear();
        edges.put("invalid", null);
        assertEquals(mapping, schema.vertices().get("Person"));
        assertEquals(Map.of("id", "id"), mapping.properties());
        assertTrue(schema.edges().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> mapping.properties().clear());
        assertThrows(UnsupportedOperationException.class, () -> schema.vertices().clear());
    }

    @Test
    void current_corruptedFile_failsInsteadOfReturningInvalidSchema() throws Exception {
        var store = new MappingStore(state, new ObjectMapper());
        var valid = new MappingStore.Published(1, Schema.load(Path.of("examples/modern/schema.json")));
        String body = new ObjectMapper().writeValueAsString(valid);
        for (String invalid : List.of("null", "{}", "{\"version\":0}",
                "{\"version\":1,\"schema\":null}", body + " {}",
                body.replace("\"version\":1", "\"version\":1,\"version\":2"),
                body.replace("\"table\":\"people\"", "\"table\":123"))) {
            Files.writeString(state.resolve("modern.json"), invalid);
            assertThrows(IOException.class, () -> store.current("modern"), invalid);
        }
        Files.writeString(state.resolve("modern.json"), body);
        assertEquals(valid, store.current("modern"));
        assertNull(store.current("absent"));
        for (String graph : Arrays.asList(null, "../outside", "", "A", "a/b"))
            assertThrows(IllegalArgumentException.class, () -> store.current(graph));
    }

    @Test
    void publish_metadataFailure_preservesPreviousVersionAndFile() throws Exception {
        var db = mock(Connection.class);
        var stmt = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenAnswer(invocation -> {
            var rows = mock(ResultSet.class);
            when(rows.next()).thenReturn(true, false);
            when(rows.getString(1)).thenReturn("id");
            when(rows.getString(2)).thenReturn("bigint");
            return rows;
        });
        var schema = new Schema(Map.of("Person", GraphFixtures.mapping("people", "id", null, null, null, null,
                Map.of("id", "id"))), Map.of());
        var store = new MappingStore(state, new ObjectMapper());
        assertEquals(1, store.publish("modern", schema, db).version());
        byte[] previous = Files.readAllBytes(state.resolve("modern.json"));
        when(stmt.executeQuery()).thenThrow(new SQLException("元数据查询失败"));
        assertThrows(SQLException.class, () -> store.publish("modern", schema, db));
        assertArrayEquals(previous, Files.readAllBytes(state.resolve("modern.json")));
        assertEquals(1, store.current("modern").version());
        try (var files = Files.list(state)) {
            assertEquals(Set.of("modern.json", ".metadata.lock", ".metadata-maintenance.lock", ".history"),
                    new HashSet<>(files.map(file -> file.getFileName().toString()).toList()));
        }
    }

    @Test
    void load_trailingOrCoercedJson_rejectsLikeHttp() throws Exception {
        String body = Files.readString(Path.of("examples/modern/schema.json"));
        Path file = state.resolve("schema.json");
        for (String invalid : List.of(body + " {}", body.replace("\"table\":\"people\"", "\"table\":123"))) {
            Files.writeString(file, invalid);
            assertThrows(IOException.class, () -> Schema.load(file));
        }
    }

    @Test
    void publish_keyTypeWhitelist_rejectsInexactOrStructuredIdentityBeforeReplacingVersion() throws Exception {
        var db = mock(Connection.class);
        var stmt = mock(PreparedStatement.class);
        when(db.prepareStatement(anyString())).thenReturn(stmt);
        var type = new java.util.concurrent.atomic.AtomicReference<>("bigint");
        when(stmt.executeQuery()).thenAnswer(invocation -> {
            var rows = mock(ResultSet.class);
            when(rows.next()).thenReturn(true, false);
            when(rows.getString(1)).thenReturn("id");
            when(rows.getString(2)).thenReturn(type.get());
            return rows;
        });
        var schema = new Schema(Map.of("V", GraphFixtures.mapping("source", "id", null, null, null, null, Map.of())), Map.of());
        var store = new MappingStore(state, new ObjectMapper());
        assertEquals(1, store.publish("types", schema, db).version());
        byte[] saved = Files.readAllBytes(state.resolve("types.json"));
        for (String invalid : List.of("float", "double", "boolean", "date", "datev2", "datetime(6)", "jsonb", "array<int>", "map<int,int>")) {
            type.set(invalid);
            assertThrows(IllegalArgumentException.class, () -> store.publish("types", schema, db), invalid);
            assertArrayEquals(saved, Files.readAllBytes(state.resolve("types.json")));
            assertEquals(1, store.current("types").version());
        }
        long version = 1;
        for (String allowed : List.of("tinyint", "smallint", "int(11)", "bigint", "largeint", "decimal(38,9)", "decimalv3(20,3)", "char(32)", "varchar(255)", "string", "text")) {
            type.set(allowed);
            assertEquals(++version, store.publish("types", schema, db).version(), allowed);
        }
    }
}
