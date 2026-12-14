package org.ontograph.cluster;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.ontograph.GraphServer;
import org.ontograph.metadata.storage.MetadataStorage;
import org.ontograph.metadata.storage.MetadataTestSupport;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 单实例真实定时检查；仅使用独立元数据库，不启动HTTP/Bolt或访问Doris。
 */
@EnabledIfEnvironmentVariable(named = "GRAPH_TEST_METADATA_DISPOSABLE", matches = "true")
class StandaloneReaderDatabaseTest {
    private static final String TOKEN = "6b5f93fb-0649-463b-8d49-de2af02e8948";
    MetadataTestSupport support;
    MetadataStorage storage;
    StandaloneReaderLifecycle lifecycle;
    WorkAdmission admission;

    @BeforeEach
    void open() throws Exception {
        support = new MetadataTestSupport();
        reset();
        String dialect = System.getenv("GRAPH_TEST_METADATA_URL").startsWith("jdbc:postgresql:") ? "postgresql" : "mysql";
        try (var input = getClass().getResourceAsStream("/metadata/" + dialect + "/V004__reader_floor.sql")) {
            assertNotNull(input);
            String sql = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (String part : sql.split(";")) if (!part.isBlank()) execute(part);
        }
        storage = new MetadataStorage(new MetadataStorage.Properties(MetadataStorage.Mode.valueOf(dialect.toUpperCase(java.util.Locale.ROOT)),
                System.getenv("GRAPH_TEST_METADATA_URL"), System.getenv("GRAPH_TEST_METADATA_USER"),
                System.getenv("GRAPH_TEST_METADATA_PASSWORD"), 4, 0, 3000, 1000, 3));
        admission = new WorkAdmission(WorkAdmissionTest.disabled(), storage);
        lifecycle = new StandaloneReaderLifecycle(WorkAdmissionTest.disabled(), storage, new ReaderAdmissionProperties(100, 15000), admission, null);
    }

    void execute(String sql) throws Exception {
        try (var connection = support.pool.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void reset() throws Exception {
        execute("UPDATE og_metadata_version SET version=2 WHERE singleton_id=1");
        execute("DROP TABLE IF EXISTS og_metadata_reader_floor_hidden");
        execute("DROP TABLE IF EXISTS og_metadata_reader_floor");
        execute("UPDATE og_metadata_maintenance SET frozen_token=NULL WHERE singleton_id=1");
    }

    @AfterEach
    void close() throws Exception {
        try {
            if (lifecycle != null) lifecycle.close();
            if (storage != null) storage.close();
            if (support != null) reset();
        } finally {
            if (support != null) support.close();
        }
    }

    void start() {
        var context = mock(ConfigurableApplicationContext.class);
        when(context.containsLocalBean("standaloneReaderLifecycle")).thenReturn(true);
        lifecycle.ready(new ApplicationReadyEvent(new SpringApplication(GraphServer.class), new String[0], context, Duration.ZERO));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), "单实例读取准入未在观察窗口内变化");
    }

    @Test
    void scheduledCheck_knownPromotionContinues_unknownRequirementStops_thenRepairRestores() throws Exception {
        assertEquals(WorkAdmission.State.STARTING, admission.state());
        start();
        assertTrue(admission.accepting());
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, "query-history-expiration-v1");
        lifecycle.check();
        assertTrue(admission.accepting());
        execute("INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')");
        await(() -> admission.state() == WorkAdmission.State.UNAVAILABLE);
        assertFalse(admission.accepting());
        execute("DELETE FROM og_metadata_reader_floor WHERE capability='future-reader'");
        await(admission::accepting);
        assertTrue(support.database.maintenanceStatus().frozen());
    }

    @Test
    void scheduledCheck_missingTableStops_repairCannotUndoDrain() throws Exception {
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, "query-history-expiration-v1");
        start();
        execute("ALTER TABLE og_metadata_reader_floor RENAME TO og_metadata_reader_floor_hidden");
        try {
            await(() -> admission.state() == WorkAdmission.State.UNAVAILABLE);
            assertFalse(admission.accepting());
        } finally {
            execute("ALTER TABLE og_metadata_reader_floor_hidden RENAME TO og_metadata_reader_floor");
        }
        await(admission::accepting);
        admission.drain();
        lifecycle.check();
        assertEquals(WorkAdmission.State.DRAINING, admission.state());
        assertFalse(admission.accepting());
    }

    @Test
    void ready_floorChangesAfterConstruction_staysClosedUntilSupported_thenCloseIsFinal() throws Exception {
        support.database.freeze(TOKEN);
        support.database.enableReaderFloor(TOKEN, "query-history-expiration-v1");
        execute("INSERT INTO og_metadata_reader_floor(capability) VALUES ('future-reader')");
        start();
        assertEquals(WorkAdmission.State.UNAVAILABLE, admission.state());
        execute("DELETE FROM og_metadata_reader_floor WHERE capability='future-reader'");
        await(admission::accepting);
        lifecycle.close();
        lifecycle.check();
        start();
        assertEquals(WorkAdmission.State.STOPPING, admission.state());
    }
}
