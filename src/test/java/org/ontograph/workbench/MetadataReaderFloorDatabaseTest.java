package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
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
        installFloorTable(support);
        fixture = DatabaseExpirationTest.fixture(root);
        support.database.freeze(TOKEN);
        seedVersionTwo(support, fixture);
    }

    // 读取门槛演练需从版本 2 开始，使用隔离库直接装载已验证的源文档，不走升级后的快照导入。
    static void seedVersionTwo(MetadataTestSupport support, DatabaseExpirationTest.Fixture fixture) throws Exception {
        MetadataSnapshots.inspect(fixture.source());
        var files = DatabaseExpirationTest.files(fixture.source().resolve("data"));
        support.database.importSnapshot(TOKEN, new java.util.TreeMap<>(files));
    }

    static void installFloorTable(MetadataTestSupport support) throws Exception {
        String dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? "postgresql" : "mysql";
        String resource = "/metadata/" + dialect + "/V004__reader_floor.sql";
        try (var input = MetadataReaderFloorDatabaseTest.class.getResourceAsStream(resource)) {
            assertNotNull(input);
            String sql = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
                for (String part : sql.split(";")) if (!part.isBlank()) statement.execute(part);
            }
        }
    }

    @AfterEach
    void close() throws Exception {
        try {
            reset();
        } finally {
            support.close();
            if (previousLoader != null) previousLoader.close();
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

    /** 指定历史发行包时，使用它自己的元数据类验证升级前后的实际读取能力。 */
    private Object previousReader(String jar) throws Exception {
        var rootUrl = java.net.URI.create("jar:" + Path.of(jar).toUri() + "!/BOOT-INF/classes/").toURL();
        var loader = new java.net.URLClassLoader(new java.net.URL[]{rootUrl}, getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("org.ontograph.")) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    var type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
            }
        };
        previousLoader = loader;
        Class<?> type = loader.loadClass(MetadataDatabase.class.getName());
        Class<?> dialect = loader.loadClass(MetadataDatabase.Dialect.class.getName());
        var kind = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:") ? "POSTGRESQL" : "MYSQL";
        return type.getConstructor(DataSource.class, dialect, int.class)
                .newInstance(support.pool, dialect.getField(kind).get(null), 3);
    }

    private java.net.URLClassLoader previousLoader;

    @Test
    void algorithmAssets_roundTripAndRejectReaderWithoutCapabilities() throws Exception {
        var db = support.database;
        String prior = System.getenv("GRAPH_TEST_PHASE3A_JAR");
        Object old = prior == null ? null : previousReader(prior);
        if (old != null) old.getClass().getMethod("verify").invoke(old);
        var capabilities = Set.of(SourceRef.CAPABILITY, WeightedPathAssets.CAPABILITY, LocalAnalysisAssets.CAPABILITY);
        for (String capability : capabilities) db.enableReaderFloor(TOKEN, capability);
        if (old != null) {
            var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> old.getClass().getMethod("verify").invoke(old));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
        }
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var source = MetadataMigrationTest.fixture(root.resolve("algorithm-source"));
        String graph = MetadataMigrationTest.GRAPH;
        var schema = new org.ontograph.metadata.MappingStore(source.state(), json).current(graph).schema();
        var store = new WorkbenchStore(source.state(), json);
        var point = java.util.Map.of("elementId", org.ontograph.exploration.ElementLookup.scope(graph)
                + org.ontograph.model.GraphValue.elementId(false, "V", "1"));
        var weights = java.util.Map.of("mappingVersion", 1, "source", point, "target", point,
                "direction", "OUT", "relationshipType", "R", "weightProperty", "cost");
        var local = new LocalAnalysisAssetsTest();
        var queries = new java.util.HashMap<String, QueryAssets.Content>();
        queries.put(UUID.randomUUID().toString(), new QueryAssets.Content("加权", null,
                "CALL algo.weightedShortestPath($options)", java.util.Map.of("options", new QueryAssets.Parameter(
                QueryAssets.Type.WEIGHTED_PATH_OPTIONS, true, json.writeValueAsString(weights)))));
        for (var kind : org.ontograph.planner.LocalGraphProcedures.Kind.values())
            queries.put(UUID.randomUUID().toString(), local.content(kind, local.options(kind, graph, "V")));
        for (var item : queries.entrySet())
            store.query(graph, item.getKey(), 0, item.getValue(), new QueryAssets.Validation(1, schema, java.util.Map.of()));
        org.ontograph.metadata.storage.MetadataMaintenance.freezeFile(source.state(), TOKEN);
        var bundle = root.resolve("algorithm-bundle");
        var report = MetadataSnapshots.exportFile(source.state(), bundle, TOKEN);
        assertEquals(capabilities, Set.copyOf(MetadataSnapshots.reviewImport(bundle).requiredCapabilities()));
        // 只清空本测试夹具的业务文档，保留已提升的版本和维护冻结。
        execute("DELETE FROM og_metadata_document");
        execute("DELETE FROM og_metadata_graph");
        assertThrows(java.io.IOException.class, () -> MetadataSnapshots.importDatabase(db, bundle, TOKEN));
        var approval = new MetadataSnapshots.ImportApproval(report.digest(), capabilities);
        assertEquals(report, MetadataSnapshots.importDatabase(db, bundle, TOKEN, approval));
        try (var other = new MetadataTestSupport()) {
            var reader = new WorkbenchStore(root.resolve("unused"), json, other.database);
            for (var item : queries.entrySet())
                assertEquals(item.getValue(), reader.query(graph, item.getKey(), 1).content());
            var reverse = root.resolve("algorithm-reverse");
            assertEquals(report, MetadataSnapshots.exportDatabase(other.database, reverse, TOKEN));
            assertEquals(report, MetadataSnapshots.importFile(reverse, root.resolve("algorithm-restored"), TOKEN, approval));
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
                TOKEN, fixture.digest(), Set.of(SourceRef.CAPABILITY, CAPABILITY));
        assertEquals(MetadataSnapshots.inspect(fixture.result()), expired.snapshot());
        Path returned = root.resolve("returned");
        assertEquals(expired.snapshot(), MetadataSnapshots.exportDatabase(support.database, returned, TOKEN));
        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                Files.readAllBytes(returned.resolve("manifest.json")));
        assertEquals(2, manifest.get("metadataVersion").intValue());
        Path restored = root.resolve("restored");
        var approval = new MetadataSnapshots.ImportApproval(expired.snapshot().digest(), Set.of(SourceRef.CAPABILITY, CAPABILITY));
        assertEquals(expired.snapshot(), MetadataSnapshots.importFile(returned, restored, TOKEN, approval));
        try (var second = new MetadataTestSupport()) {
            assertEquals(3, second.database.readerFloor().metadataVersion());
            assertTrue(MetadataSnapshots.reviewDatabaseExpiration(second.database, fixture.source(), fixture.planFile(),
                    TOKEN, fixture.digest()).assessment().resumable());
        }
    }
}
