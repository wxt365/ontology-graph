package org.ontograph.metadata.storage;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.ontograph.observability.MetadataHealthIndicator;
import org.ontograph.workbench.QueryHistoryMaintenance;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 不启动数据库；验证旧结构兼容、持久要求拒绝和健康检查的共同读取路径。
 */
class MetadataReaderFloorTest {
    private record Fixture(DataSource source, Connection connection, MetadataDatabase database) {
    }

    private Fixture fixture(int version, List<String> capabilities) throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            var statement = mock(PreparedStatement.class);
            var rows = mock(ResultSet.class);
            if (sql.startsWith("SELECT version FROM og_metadata_version")) {
                when(rows.next()).thenReturn(true, false);
                when(rows.getInt(1)).thenReturn(version);
            } else if (sql.startsWith("SELECT capability FROM")) {
                var index = new java.util.concurrent.atomic.AtomicInteger(-1);
                when(rows.next()).thenAnswer(value -> index.incrementAndGet() < capabilities.size());
                when(rows.getString(1)).thenAnswer(value -> capabilities.get(index.get()));
            } else if (sql.startsWith("SELECT frozen_token")) {
                when(rows.next()).thenReturn(true, false);
            }
            when(statement.executeQuery()).thenReturn(rows);
            return statement;
        });
        return new Fixture(source, connection,
                new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3));
    }

    @Test
    void verify_versionTwoNeverRequiresOptionalTable() throws Exception {
        var fixture = fixture(2, List.of());
        assertDoesNotThrow(fixture.database()::verify);
        assertEquals(new MetadataReaderFloor.Status(2, List.of()), fixture.database().readerFloor());
        verify(fixture.connection(), never()).prepareStatement(startsWith("SELECT capability FROM"));
    }

    @Test
    void verify_versionThreeRequiresRecognizedNonemptySet() throws Exception {
        var fixture = fixture(3, List.of(QueryHistoryMaintenance.CAPABILITY));
        assertDoesNotThrow(fixture.database()::verify);
        assertEquals(new MetadataReaderFloor.Status(3, List.of(QueryHistoryMaintenance.CAPABILITY)),
                fixture.database().readerFloor());
        for (var requirements : List.of(List.<String>of(), List.of("future-reader"),
                List.of(QueryHistoryMaintenance.CAPABILITY, QueryHistoryMaintenance.CAPABILITY))) {
            var invalid = fixture(3, requirements);
            assertThrows(IllegalStateException.class, invalid.database()::verify);
            assertThrows(IllegalStateException.class, invalid.database()::readerFloor);
        }
    }

    @Test
    void verify_localAnalysisCapabilityPreservesCombinedRequirements() throws Exception {
        var required = List.of(org.ontograph.workbench.LocalAnalysisAssets.CAPABILITY,
                QueryHistoryMaintenance.CAPABILITY, org.ontograph.workbench.ReachabilityAssets.CAPABILITY);
        var fixture = fixture(3, required);
        fixture.database().verify();
        assertEquals(required, fixture.database().readerFloor().requiredCapabilities());
        MetadataReaderFloor.validateCapability(org.ontograph.workbench.LocalAnalysisAssets.CAPABILITY);
    }

    @Test
    void verify_unknownStorageVersionsFailBeforeCapabilityLookup() throws Exception {
        for (int version : new int[]{0, 1, 4, Integer.MAX_VALUE}) {
            var fixture = fixture(version, List.of(QueryHistoryMaintenance.CAPABILITY));
            assertThrows(IllegalStateException.class, fixture.database()::verify);
            verify(fixture.connection(), never()).prepareStatement(startsWith("SELECT capability FROM"));
        }
    }

    @Test
    void enable_invalidCapabilityOrTokenNeverConnects() throws Exception {
        var source = mock(DataSource.class);
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3);
        for (String capability : new String[]{null, "", "unknown-reader"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> database.enableReaderFloor(UUID.randomUUID().toString(), capability));
        }
        assertThrows(IllegalArgumentException.class,
                () -> database.enableReaderFloor("invalid", QueryHistoryMaintenance.CAPABILITY));
        verifyNoInteractions(source);
    }

    @Test
    void health_unsupportedPersistentReaderIsDownWithoutExposingItsValue() throws Exception {
        var fixture = fixture(3, List.of("future-private-reader"));
        try (var storage = new MetadataStorage(new MetadataStorage.Properties(
                MetadataStorage.Mode.FILE, "", "", "", 2, 0, 3000, 1000, 3))) {
            var field = MetadataStorage.class.getDeclaredField("database");
            field.setAccessible(true);
            field.set(storage, fixture.database());
            var health = new MetadataHealthIndicator(storage).health();
            assertEquals("DOWN", health.getStatus().getCode());
            assertTrue(health.getDetails().isEmpty());
            assertFalse(health.toString().contains("future-private-reader"));
        }
    }
}
