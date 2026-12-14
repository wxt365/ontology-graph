package org.ontograph.workbench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataReaderFloor;
import org.ontograph.metadata.storage.MetadataSnapshots;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.MetadataTestSupport;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/**
 * 独占可丢弃库，逐项恢复版本2，不在用户元数据库部署脚本。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class MetadataReaderFloorDatabaseTest {
    @TempDir
    Path root;
    MetadataTestSupport support;
    DatabaseExpirationTest.Fixture fixture;
    private static final String TOKEN = MetadataMigrationTest.TOKEN;
    private static final String CAPABILITY = QueryHistoryMaintenance.CAPABILITY;

    @BeforeEach
    void open() throws Exception {
        support = new MetadataTestSupport();
        reset();
        String dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? "postgresql" : "mysql";
        String resource = "/metadata/" + dialect + "/V004__reader_floor.sql";
        try (var input = getClass().getResourceAsStream(resource)) {
            assertNotNull(input);
            String sql = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
                for (String part : sql.split(";")) if (!part.isBlank()) statement.execute(part);
            }
        }
        fixture = DatabaseExpirationTest.fixture(root);
        support.database.freeze(TOKEN);
        MetadataSnapshots.importDatabase(support.database, fixture.source(), TOKEN);
    }

    @AfterEach
    void close() throws Exception {
        try {
            reset();
        } finally {
            support.close();
        }
    }

    private void execute(String sql) throws SQLException {
        try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void reset() throws SQLException {
        execute("UPDATE og_metadata_version SET version=2 WHERE singleton_id=1");
        execute("DROP TABLE IF EXISTS og_metadata_reader_floor");
        execute("DELETE FROM og_metadata_document");
        execute("DELETE FROM og_metadata_graph");
        execute("UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1");
    }

    private long floorRows() throws SQLException {
        try (var connection = support.pool.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM og_metadata_reader_floor")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    @Test
    void enable_preparedTableKeepsVersionTwo_thenPersistsFloorAcrossPoolsWithoutChangingDocuments() throws Exception {
        var database = support.database;
        assertEquals(new MetadataReaderFloor.Status(2, java.util.List.of()), database.readerFloor());
        var before = database.snapshot(TOKEN);
        var enabled = database.enableReaderFloor(TOKEN, CAPABILITY);
        assertFalse(enabled.reused());
        assertEquals(3, enabled.floor().metadataVersion());
        assertEquals(java.util.List.of(CAPABILITY), enabled.floor().requiredCapabilities());
        assertTrue(database.enableReaderFloor(TOKEN, CAPABILITY).reused());
        DatabaseExpirationTest.assertBytes(before, database.snapshot(TOKEN));
        try (var second = new MetadataTestSupport()) {
            assertEquals(enabled.floor(), second.database.readerFloor());
            assertDoesNotThrow(second.database::verify);
            assertTrue(second.database.maintenanceStatus().frozen());
            DatabaseExpirationTest.assertBytes(before, second.database.snapshot(TOKEN));
        }
    }

    @Test
    void enable_requiresSameFreezeAndKnownCapability_andMissingTableDoesNotRaiseVersion() throws Exception {
        var database = support.database;
        var before = database.snapshot(TOKEN);
        assertThrows(IllegalStateException.class,
                () -> database.enableReaderFloor(UUID.randomUUID().toString(), CAPABILITY));
        assertThrows(IllegalArgumentException.class, () -> database.enableReaderFloor(TOKEN, "future-reader"));
        database.thaw(TOKEN);
        assertThrows(IllegalStateException.class, () -> database.enableReaderFloor(TOKEN, CAPABILITY));
        database.freeze(TOKEN);
        assertEquals(0, floorRows());
        execute("DROP TABLE og_metadata_reader_floor");
        assertThrows(MetadataFailure.class, () -> database.enableReaderFloor(TOKEN, CAPABILITY));
        assertEquals(2, database.readerFloor().metadataVersion());
        assertDoesNotThrow(database::verify);
        DatabaseExpirationTest.assertBytes(before, database.snapshot(TOKEN));
    }

    private MetadataDatabase using(Connection connection) throws SQLException {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenReturn(connection);
        var dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? MetadataDatabase.Dialect.POSTGRESQL : MetadataDatabase.Dialect.MYSQL;
        return new MetadataDatabase(source, dialect, 3);
    }

    @Test
    void enable_failureAfterVersionUpdateRollsBackVersionAndCapabilityTogether() throws Exception {
        var before = support.database.snapshot(TOKEN);
        var raw = support.pool.getConnection();
        var connection = mock(Connection.class, delegatesTo(raw));
        doAnswer(call -> {
            var real = raw.prepareStatement(call.getArgument(0, String.class));
            var statement = mock(PreparedStatement.class, delegatesTo(real));
            doAnswer(update -> {
                real.executeUpdate();
                throw new SQLException("测试版本更新后中断", "42000");
            }).when(statement).executeUpdate();
            return statement;
        }).when(connection).prepareStatement(startsWith("UPDATE og_metadata_version SET version=3"));
        assertThrows(MetadataFailure.class, () -> using(connection).enableReaderFloor(TOKEN, CAPABILITY));
        verify(connection).rollback();
        verify(connection, never()).commit();
        assertEquals(2, support.database.readerFloor().metadataVersion());
        assertEquals(0, floorRows());
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
    }

    @Test
    void enable_lostCommitResponseDoesNotReplay_andOriginalTokenFindsCompletedFloor() throws Exception {
        var before = support.database.snapshot(TOKEN);
        var raw = support.pool.getConnection();
        var connection = mock(Connection.class, delegatesTo(raw));
        doAnswer(call -> {
            raw.commit();
            throw new SQLException("测试启用读取门槛响应丢失", "08006");
        }).when(connection).commit();
        var failure = assertThrows(MetadataFailure.class, () -> using(connection).enableReaderFloor(TOKEN, CAPABILITY));
        assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, failure.reason());
        verify(connection, times(1)).commit();
        try (var second = new MetadataTestSupport()) {
            assertEquals(3, second.database.readerFloor().metadataVersion());
            assertTrue(second.database.enableReaderFloor(TOKEN, CAPABILITY).reused());
            assertEquals(1, floorRows());
            DatabaseExpirationTest.assertBytes(before, second.database.snapshot(TOKEN));
        }
    }

    @Test
    void verify_unknownOrMissingFloorRejectsNewPoolAndExistingHealthVerification() throws Exception {
        support.database.enableReaderFloor(TOKEN, CAPABILITY);
        for (String sql : new String[]{"DELETE FROM og_metadata_reader_floor",
                "INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')"}) {
            execute(sql);
            assertThrows(IllegalStateException.class, support.database::verify);
            assertThrows(IllegalStateException.class, support.database::readerFloor);
            var properties = new MetadataStorage.Properties(
                    System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                            ? MetadataStorage.Mode.POSTGRESQL : MetadataStorage.Mode.MYSQL,
                    System.getenv("GRAPH_TEST_METADATA_URL"), System.getenv("GRAPH_TEST_METADATA_USER"),
                    System.getenv("GRAPH_TEST_METADATA_PASSWORD"), 2, 0, 3000, 1000, 3);
            assertThrows(IllegalStateException.class, () -> new MetadataStorage(properties));
        }
    }

    @Test
    void enable_concurrentSameCapabilityHasOnePromotion_andNestedTransactionCannotActivate() throws Exception {
        try (var second = new MetadataTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> support.database.enableReaderFloor(TOKEN, CAPABILITY));
            var other = executor.submit(() -> second.database.enableReaderFloor(TOKEN, CAPABILITY));
            var a = first.get(5, TimeUnit.SECONDS);
            var b = other.get(5, TimeUnit.SECONDS);
            assertNotEquals(a.reused(), b.reused());
            assertEquals(a.floor(), b.floor());
            assertEquals(1, floorRows());
        }
        support.database.thaw(TOKEN);
        assertThrows(IllegalStateException.class, () -> support.database.transactionIo(Set.of("floor-test"),
                () -> support.database.enableReaderFloor(TOKEN, CAPABILITY)));
    }

    @Test
    void enable_unknownPreparedRequirementIsNotSilentlyRemovedOrActivated() throws Exception {
        execute("INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')");
        var before = support.database.snapshot(TOKEN);
        assertThrows(IllegalStateException.class, () -> support.database.enableReaderFloor(TOKEN, CAPABILITY));
        assertEquals(2, support.database.readerFloor().metadataVersion());
        assertEquals(1, floorRows());
        DatabaseExpirationTest.assertBytes(before, support.database.snapshot(TOKEN));
    }

    @Test
    void enabledFloor_keepsExpirationAndDocumentMigrationContractsIndependentFromStorageVersion() throws Exception {
        support.database.enableReaderFloor(TOKEN, CAPABILITY);
        var expired = MetadataSnapshots.expireDatabase(support.database, fixture.source(), fixture.planFile(),
                TOKEN, fixture.digest(), Set.of(CAPABILITY));
        assertEquals(MetadataSnapshots.inspect(fixture.result()), expired.snapshot());
        Path returned = root.resolve("returned");
        assertEquals(expired.snapshot(), MetadataSnapshots.exportDatabase(support.database, returned, TOKEN));
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                Files.readAllBytes(returned.resolve("manifest.json")));
        assertEquals(2, manifest.get("metadataVersion").intValue());
        Path restored = root.resolve("restored");
        var approval = new MetadataSnapshots.ImportApproval(expired.snapshot().digest(), Set.of(CAPABILITY));
        assertEquals(expired.snapshot(), MetadataSnapshots.importFile(returned, restored, TOKEN, approval));
        try (var second = new MetadataTestSupport()) {
            assertEquals(3, second.database.readerFloor().metadataVersion());
            assertTrue(MetadataSnapshots.reviewDatabaseExpiration(second.database, fixture.source(), fixture.planFile(),
                    TOKEN, fixture.digest()).assessment().resumable());
        }
    }
}
