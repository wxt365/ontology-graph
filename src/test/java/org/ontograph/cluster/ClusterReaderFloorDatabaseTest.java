package org.ontograph.cluster;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.GraphServer;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.bolt.BoltProperties;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.MetadataTestSupport;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.boot.context.event.ApplicationReadyEvent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 实际定时心跳与独立元数据库；不启动HTTP/Bolt，不连接Doris。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class ClusterReaderFloorDatabaseTest {
    private static final String TOKEN = "c16dd63d-b26c-4fab-b817-e93ebc24cb71";
    private static final String CAPABILITY = "query-history-expiration-v1";
    MetadataTestSupport support;
    Fixture running;

    @BeforeEach
    void open() throws Exception {
        support = new MetadataTestSupport();
        reset();
        String dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:")
                ? "postgresql" : "mysql";
        try (var input = getClass().getResourceAsStream("/metadata/" + dialect + "/V004__reader_floor.sql");
             var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
            assertNotNull(input);
            String sql = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (String part : sql.split(";")) if (!part.isBlank()) statement.execute(part);
        }
    }

    private void execute(String sql) throws Exception {
        try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void reset() throws Exception {
        execute("UPDATE og_metadata_version SET version=2 WHERE singleton_id=1");
        execute("DROP TABLE IF EXISTS og_metadata_reader_floor_hidden");
        execute("DROP TABLE IF EXISTS og_metadata_reader_floor");
        execute("UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1");
        execute("DELETE FROM og_execution_owner");
        execute("DELETE FROM og_cluster_node");
    }

    @AfterEach
    void close() throws Exception {
        try {
            if (running != null) running.close();
            reset();
        } finally {
            support.close();
        }
    }

    final class Fixture implements AutoCloseable {
        final MetadataStorage storage;
        final InstanceIdentity identity = new InstanceIdentity();
        final WorkAdmission admission;
        final ClusterLifecycle lifecycle;
        final ApplicationReadyEvent ready;

        Fixture() throws Exception {
            String url = System.getenv("GRAPH_TEST_METADATA_URL");
            storage = new MetadataStorage(new MetadataStorage.Properties(url.startsWith("jdbc:postgresql:")
                    ? MetadataStorage.Mode.POSTGRESQL : MetadataStorage.Mode.MYSQL,
                    url, System.getenv("GRAPH_TEST_METADATA_USER"), System.getenv("GRAPH_TEST_METADATA_PASSWORD"),
                    4, 0, 3000, 1000, 3));
            var properties = new ClusterProperties(true, "node-a", Map.of(
                    "node-a", URI.create("http://127.0.0.1:18080"),
                    "node-b", URI.create("http://127.0.0.1:18081")), 100, 15000, 3600000, 30000, 60000, 8);
            admission = new WorkAdmission(properties);
            var bolt = new BoltProperties();
            bolt.setEnabled(false);
            var authentication = new HttpAuthProperties();
            authentication.setUsername("fixture");
            authentication.setPassword("test-only-password");
            lifecycle = new ClusterLifecycle(properties, storage, identity, admission,
                    new HttpExecutions(1024, 30000, 120000), mock(GraphService.class), null, bolt,
                    authentication, 120000, 30000);
            var context = mock(ConfigurableApplicationContext.class);
            when(context.containsLocalBean("clusterLifecycle")).thenReturn(true);
            doAnswer(call -> {
                lifecycle.close();
                return null;
            }).when(context).close();
            ready = new ApplicationReadyEvent(new SpringApplication(GraphServer.class), new String[0],
                    context, Duration.ZERO);
        }

        @Override
        public void close() {
            lifecycle.close();
            storage.close();
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), "本地隔离库场景未在观察窗口完成");
    }

    @Test
    void scheduledHeartbeat_knownPromotionContinuesButUnknownReaderStops_andDrainNeedsExplicitResume()
            throws Exception {
        running = new Fixture();
        running.lifecycle.ready(running.ready);
        assertTrue(running.admission.accepting());
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, CAPABILITY);
        running.lifecycle.heartbeat();
        assertTrue(running.admission.accepting());
        execute("INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')");
        await(() -> running.admission.state() == WorkAdmission.State.UNAVAILABLE);
        assertTrue(running.admission.existingReachable());
        await(() -> {
            try {
                return running.lifecycle.repository().node(running.identity.id()).state().equals("UNAVAILABLE");
            } catch (Exception error) {
                return false;
            }
        });
        assertEquals("CLUSTER_READER_NOT_READY",
                assertThrows(ClusterFailure.class, () -> running.lifecycle.command("RESUME")).code());
        running.lifecycle.command("DRAIN");
        assertThrows(ClusterFailure.class, () -> running.lifecycle.command("RESUME"));
        execute("DELETE FROM og_metadata_reader_floor WHERE capability='future-reader'");
        running.lifecycle.heartbeat();
        assertEquals(WorkAdmission.State.DRAINING, running.admission.state());
        assertFalse(running.admission.accepting());
        assertEquals(WorkAdmission.State.READY, running.lifecycle.command("RESUME").state());
        assertTrue(support.database.maintenanceStatus().frozen());
    }

    @Test
    void scheduledHeartbeat_readerTableUnavailableStops_thenVerifiedRepairCanRestoreReady() throws Exception {
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, CAPABILITY);
        running = new Fixture();
        running.lifecycle.ready(running.ready);
        execute("ALTER TABLE og_metadata_reader_floor RENAME TO og_metadata_reader_floor_hidden");
        try {
            await(() -> running.admission.state() == WorkAdmission.State.UNAVAILABLE);
            assertFalse(running.admission.accepting());
            assertTrue(running.admission.existingReachable());
        } finally {
            execute("ALTER TABLE og_metadata_reader_floor_hidden RENAME TO og_metadata_reader_floor");
        }
        await(() -> running.admission.accepting());
        assertEquals(WorkAdmission.State.READY, running.admission.state());
    }

    @Test
    void startup_floorChangesAfterConstruction_stillCannotRegisterReady() throws Exception {
        running = new Fixture();
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, CAPABILITY);
        execute("INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')");
        assertEquals("CLUSTER_READER_NOT_READY",
                assertThrows(ClusterFailure.class, () -> running.lifecycle.ready(running.ready)).code());
        assertFalse(running.admission.accepting());
        assertNull(running.lifecycle.repository().node(running.identity.id()));
    }
}
