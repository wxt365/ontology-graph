package org.ontograph.metadata;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DorisNativeTypeTest {
    @TempDir
    Path state;

    Connection metadata(String nativeType, boolean present) throws Exception {
        var db = mock(Connection.class);
        var columns = mock(PreparedStatement.class);
        var describe = mock(PreparedStatement.class);
        when(db.prepareStatement(contains("information_schema"))).thenReturn(columns);
        when(db.prepareStatement("DESC `internal`.`graph_demo`.`source`")).thenReturn(describe);
        var raw = mock(ResultSet.class);
        when(raw.next()).thenReturn(true, false);
        when(raw.getString(1)).thenReturn("id");
        when(raw.getString(2)).thenReturn("tinyint(1)");
        when(columns.executeQuery()).thenReturn(raw);
        var nativeRows = mock(ResultSet.class);
        when(nativeRows.next()).thenReturn(present, false);
        when(nativeRows.getString(1)).thenReturn("id");
        when(nativeRows.getString(2)).thenReturn(nativeType);
        when(describe.executeQuery()).thenReturn(nativeRows);
        return db;
    }

    @Test
    void publish_booleanCompatibilityAlias_isNotAcceptedAsIntegerIdentity() throws Exception {
        var store = new MappingStore(state, new ObjectMapper());
        var db = metadata("boolean", true);
        assertThrows(IllegalArgumentException.class, () -> store.publish("example", MappingVersionsTest.schema("a"), db));
        assertNull(store.current("example"));
        verify(db).prepareStatement("DESC `internal`.`graph_demo`.`source`");
    }

    @Test
    void publish_unresolvedAliasFailsButNativeIntegerCanPublish() throws Exception {
        var store = new MappingStore(state, new ObjectMapper());
        assertThrows(SQLException.class, () -> store.publish("example", MappingVersionsTest.schema("a"), metadata("boolean", false)));
        assertEquals(1, store.publish("example", MappingVersionsTest.schema("a"), metadata("tinyint", true)).version());
    }
}
