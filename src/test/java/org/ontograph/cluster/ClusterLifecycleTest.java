package org.ontograph.cluster;

import java.net.URI;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.ontograph.GraphServer;
import org.ontograph.api.execution.HttpExecutions;
import org.ontograph.bolt.BoltProperties;
import org.ontograph.metadata.storage.*;
import org.ontograph.security.HttpAuthProperties;
import org.ontograph.service.GraphService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 使用可控JDBC/健康依赖验证时序，不启动端口或访问真实数据库。
 */
class ClusterLifecycleTest {
    static final class Fixture implements AutoCloseable {
        final CountDownLatch healthEntered = new CountDownLatch(1), metadataEntered = new CountDownLatch(1), registerEntered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1), contextClosed = new CountDownLatch(1);
        final AtomicBoolean blockHealth = new AtomicBoolean(), blockMetadata = new AtomicBoolean(), storedStopped = new AtomicBoolean();
        final AtomicBoolean blockRegister = new AtomicBoolean();
        final AtomicBoolean blockFloor = new AtomicBoolean(), blockUnavailable = new AtomicBoolean();
        final CountDownLatch floorEntered = new CountDownLatch(1), unavailableEntered = new CountDownLatch(1);
        final AtomicInteger metadataVersion = new AtomicInteger(2);
        final AtomicReference<String> requiredReader = new AtomicReference<>("query-history-expiration-v1");
        final AtomicBoolean floorUnavailable = new AtomicBoolean();
        final AtomicInteger stops = new AtomicInteger(), closes = new AtomicInteger();
        final AtomicReference<String> storedState = new AtomicReference<>();
        final ClusterProperties properties = new ClusterProperties(true, "node-a",
                Map.of("node-a", URI.create("http://127.0.0.1:18080"), "node-b", URI.create("http://127.0.0.1:18081")),
                10000, 30000, 3600000, 1000, 60000, 8);
        final WorkAdmission admission = new WorkAdmission(properties);
        final GraphService graphs = mock(GraphService.class);
        final ClusterLifecycle lifecycle;
        final ApplicationReadyEvent readyEvent;
        final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

        Fixture() throws Exception {
            this(true);
        }

        Fixture(boolean start) throws Exception {
            var source = mock(DataSource.class);
            var connection = mock(Connection.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.createStatement()).thenReturn(mock(Statement.class));
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                var statement = mock(PreparedStatement.class);
                var rows = mock(ResultSet.class);
                when(rows.next()).thenReturn(true, false);
                when(rows.getInt(1)).thenReturn(1);
                if (sql.startsWith("SELECT version FROM og_metadata_version")) {
                    when(rows.getInt(1)).thenAnswer(value -> metadataVersion.get());
                }
                if (sql.startsWith("SELECT capability FROM og_metadata_reader_floor")) {
                    when(rows.getString(1)).thenAnswer(value -> requiredReader.get());
                }
                when(statement.executeQuery()).thenReturn(rows);
                if (sql.startsWith("SELECT version FROM og_metadata_version")) {
                    when(statement.executeQuery()).thenAnswer(value -> {
                        if (blockFloor.get()) {
                            floorEntered.countDown();
                            awaitRelease();
                        }
                        if (floorUnavailable.get()) throw new SQLException("private connection details", "08006");
                        return rows;
                    });
                }
                var state = new AtomicReference<String>();
                doAnswer(value -> {
                    if (value.<Integer>getArgument(0) == 1) state.set(value.getArgument(1));
                    return null;
                })
                        .when(statement).setString(anyInt(), anyString());
                when(statement.executeUpdate()).thenAnswer(value -> {
                    if (sql.startsWith("UPDATE og_cluster_node SET instance_id=") && blockRegister.get()) {
                        registerEntered.countDown();
                        awaitRelease();
                    }
                    if (sql.startsWith("UPDATE og_cluster_node SET state=")) {
                        if ("UNAVAILABLE".equals(state.get()) && blockUnavailable.get()) {
                            unavailableEntered.countDown();
                            awaitRelease();
                        }
                        if ("DRAINING".equals(state.get()) && blockMetadata.get()) {
                            metadataEntered.countDown();
                            awaitRelease();
                        }
                        if (storedStopped.get() && !"STOPPED".equals(state.get())) return 0;
                        storedState.set(state.get());
                        if ("STOPPED".equals(state.get())) {
                            storedStopped.set(true);
                            stops.incrementAndGet();
                        }
                    }
                    return 1;
                });
                return statement;
            });
            var storage = new MetadataStorage(new MetadataStorage.Properties(MetadataStorage.Mode.FILE, "", "", "", 2, 0, 3000, 1000, 5));
            var field = MetadataStorage.class.getDeclaredField("database");
            field.setAccessible(true);
            field.set(storage, new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 5));
            doAnswer(call -> {
                if (blockHealth.get()) {
                    healthEntered.countDown();
                    awaitRelease();
                }
                return null;
            }).when(graphs).verifyDoris();
            var auth = new HttpAuthProperties();
            auth.setUsername("fixture");
            auth.setPassword("fixture-password");
            lifecycle = new ClusterLifecycle(properties, storage, new InstanceIdentity(), admission,
                    new HttpExecutions(1024, 30000, 120000), graphs, null, mock(BoltProperties.class), auth, 120000, 30000);
            var context = mock(ConfigurableApplicationContext.class);
            when(context.containsLocalBean("clusterLifecycle")).thenReturn(true);
            doAnswer(call -> {
                closes.incrementAndGet();
                lifecycle.close();
                contextClosed.countDown();
                return null;
            }).when(context).close();
            readyEvent = new ApplicationReadyEvent(new SpringApplication(GraphServer.class), new String[0], context, Duration.ZERO);
            if (start) lifecycle.ready(readyEvent);
        }

        void awaitRelease() throws InterruptedException {
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试依赖未释放");
        }

        @Override
        public void close() {
            release.countDown();
            lifecycle.close();
            workers.close();
        }
    }

    @Test
    void heartbeat_dorisFailure_logsSafeDependencyAndKeepsFailClosedUntilVerifiedRecovery() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ClusterLifecycle.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (var f = new Fixture()) {
            doThrow(new SQLTransientConnectionException("private-password-and-url", "08001"))
                    .when(f.graphs).verifyDoris();
            f.lifecycle.heartbeat();
            assertFalse(f.admission.accepting());
            assertEquals(WorkAdmission.State.UNAVAILABLE, f.admission.state());
            assertEquals("UNAVAILABLE", f.storedState.get());
            assertEquals(1, logs.list.size());
            var event = logs.list.getFirst();
            assertTrue(event.getFormattedMessage().contains("dependency=DORIS type=SQLTransientConnectionException"));
            assertFalse(event.getFormattedMessage().contains("private-password-and-url"));
            assertNull(event.getThrowableProxy());
            doNothing().when(f.graphs).verifyDoris();
            f.lifecycle.heartbeat();
            assertTrue(f.admission.accepting());
            assertEquals("READY", f.storedState.get());
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void deadline_blockedHealthCheck_doesNotDelayCloseOrAllowLateRenewal() throws Exception {
        try (var f = new Fixture()) {
            f.lifecycle.command("DRAIN");
            f.blockHealth.set(true);
            var heartbeat = f.workers.submit(f.lifecycle::heartbeat);
            assertTrue(f.healthEntered.await(2, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofMillis(500), () -> assertEquals(WorkAdmission.State.DRAINING, f.lifecycle.status().state()));
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS), "独立截止不能等待健康检查返回");
            f.release.countDown();
            heartbeat.get(2, TimeUnit.SECONDS);
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            assertEquals("STOPPED", f.storedState.get());
            assertEquals(1, f.closes.get());
            assertThrows(ClusterFailure.class, () -> f.lifecycle.command("RESUME"));
        }
    }

    @Test
    void deadline_blockedMetadataWrite_lateCompletionCannotReviveStoppedNode() throws Exception {
        try (var f = new Fixture()) {
            f.lifecycle.command("DRAIN");
            f.blockMetadata.set(true);
            var heartbeat = f.workers.submit(f.lifecycle::heartbeat);
            assertTrue(f.metadataEntered.await(2, TimeUnit.SECONDS));
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS));
            f.release.countDown();
            heartbeat.get(2, TimeUnit.SECONDS);
            assertEquals("STOPPED", f.storedState.get());
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            f.lifecycle.close();
            assertEquals(1, f.stops.get());
            assertEquals(1, f.closes.get());
        }
    }

    @Test
    void resume_healthResponseAfterDeadline_cannotRestoreAdmission() throws Exception {
        try (var f = new Fixture()) {
            f.lifecycle.command("DRAIN");
            f.blockHealth.set(true);
            var resume = f.workers.submit(() -> f.lifecycle.command("RESUME"));
            assertTrue(f.healthEntered.await(2, TimeUnit.SECONDS));
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS));
            f.release.countDown();
            assertInstanceOf(ClusterFailure.class, assertThrows(ExecutionException.class, () -> resume.get(2, TimeUnit.SECONDS)).getCause());
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            assertEquals("STOPPED", f.storedState.get());
        }
    }

    @Test
    void resume_beforeDeadline_cancelsOldTimerAndNextDrainHasOwnDeadline() throws Exception {
        try (var f = new Fixture()) {
            long remaining = f.lifecycle.command("DRAIN").drainRemainingMs();
            assertTrue(f.lifecycle.command("DRAIN").drainRemainingMs() <= remaining, "重复排空不能延长截止");
            assertEquals(WorkAdmission.State.READY, f.lifecycle.command("RESUME").state());
            assertFalse(f.contextClosed.await(1200, TimeUnit.MILLISECONDS));
            f.lifecycle.command("DRAIN");
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS));
            assertEquals(1, f.closes.get());
        }
    }

    @Test
    void drain_duringBlockedHeartbeat_startsDeadlineBeforeRegistryAcknowledgement() throws Exception {
        try (var f = new Fixture()) {
            f.blockHealth.set(true);
            var heartbeat = f.workers.submit(f.lifecycle::heartbeat);
            assertTrue(f.healthEntered.await(2, TimeUnit.SECONDS));
            var drain = f.workers.submit(() -> f.lifecycle.command("DRAIN"));
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS), "排空不能先等待旧心跳释放更新锁才开始计时");
            f.release.countDown();
            heartbeat.get(2, TimeUnit.SECONDS);
            assertInstanceOf(ClusterFailure.class, assertThrows(ExecutionException.class, () -> drain.get(2, TimeUnit.SECONDS)).getCause());
            assertEquals(WorkAdmission.State.STOPPING, f.lifecycle.status().state());
        }
    }

    @Test
    void startup_registrationCompletesAfterClose_leavesStoppedMembershipAndNoNewScheduler() throws Exception {
        try (var f = new Fixture(false)) {
            f.blockRegister.set(true);
            var startup = f.workers.submit(() -> {
                f.lifecycle.ready(f.readyEvent);
                return true;
            });
            assertTrue(f.registerEntered.await(2, TimeUnit.SECONDS));
            f.lifecycle.close();
            f.release.countDown();
            assertTrue(startup.get(2, TimeUnit.SECONDS));
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            assertEquals("STOPPED", f.storedState.get());
            assertEquals(1, f.stops.get());
            assertThrows(ClusterFailure.class, () -> f.lifecycle.command("DRAIN"));
        }
    }

    @Test
    void startup_healthCheckCompletesAfterClose_doesNotStartRegistration() throws Exception {
        try (var f = new Fixture(false)) {
            f.blockHealth.set(true);
            var startup = f.workers.submit(() -> {
                f.lifecycle.ready(f.readyEvent);
                return true;
            });
            assertTrue(f.healthEntered.await(2, TimeUnit.SECONDS));
            f.lifecycle.close();
            f.release.countDown();
            assertTrue(startup.get(2, TimeUnit.SECONDS));
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            assertNull(f.storedState.get());
            assertEquals(0, f.stops.get());
        }
    }

    @Test
    void heartbeat_unknownReaderClosesAdmissionAndCompatibleRecheckRestoresIt() throws Exception {
        try (var f = new Fixture()) {
            f.metadataVersion.set(3);
            f.requiredReader.set("future-reader");
            f.lifecycle.heartbeat();
            assertEquals(WorkAdmission.State.UNAVAILABLE, f.admission.state());
            assertFalse(f.admission.accepting());
            assertTrue(f.admission.existingReachable());
            assertEquals("UNAVAILABLE", f.storedState.get());
            f.requiredReader.set("query-history-expiration-v1");
            f.lifecycle.heartbeat();
            assertEquals(WorkAdmission.State.READY, f.admission.state());
            assertTrue(f.admission.accepting());
        }
    }

    @Test
    void heartbeat_failedReaderCheckStopsLocalWorkBeforeUnavailableRegistryWriteCompletes() throws Exception {
        try (var f = new Fixture()) {
            f.metadataVersion.set(3);
            f.requiredReader.set("future-reader");
            f.blockUnavailable.set(true);
            var heartbeat = f.workers.submit(f.lifecycle::heartbeat);
            assertTrue(f.unavailableEntered.await(2, TimeUnit.SECONDS));
            assertFalse(f.admission.accepting());
            assertTrue(f.admission.existingReachable());
            f.release.countDown();
            heartbeat.get(2, TimeUnit.SECONDS);
            assertEquals("UNAVAILABLE", f.storedState.get());
        }
    }

    @Test
    void heartbeat_readerStoreUnavailableFailsClosed_andLaterChecksCanRecover() throws Exception {
        try (var f = new Fixture()) {
            f.floorUnavailable.set(true);
            f.lifecycle.heartbeat();
            assertFalse(f.admission.accepting());
            assertEquals(WorkAdmission.State.UNAVAILABLE, f.admission.state());
            f.floorUnavailable.set(false);
            f.lifecycle.heartbeat();
            assertTrue(f.admission.accepting());
        }
    }

    @Test
    void resume_incompatibleReaderCannotRestoreDrain_orKeepAlreadyReadyInstanceAccepting() throws Exception {
        try (var f = new Fixture()) {
            f.metadataVersion.set(3);
            f.requiredReader.set("future-reader");
            var readyFailure = assertThrows(ClusterFailure.class, () -> f.lifecycle.command("RESUME"));
            assertEquals("CLUSTER_READER_NOT_READY", readyFailure.code());
            assertFalse(f.admission.accepting());
            f.lifecycle.command("DRAIN");
            var failure = assertThrows(ClusterFailure.class, () -> f.lifecycle.command("RESUME"));
            assertEquals(WorkAdmission.State.DRAINING, f.admission.state());
            assertFalse(f.admission.accepting());
            assertFalse(failure.getMessage().contains("future-reader"));
            f.requiredReader.set("query-history-expiration-v1");
            assertEquals(WorkAdmission.State.READY, f.lifecycle.command("RESUME").state());
        }
    }

    @Test
    void startup_incompatibleReaderNeverRegistersMembership() throws Exception {
        try (var f = new Fixture(false)) {
            f.metadataVersion.set(3);
            f.requiredReader.set("future-reader");
            assertEquals("CLUSTER_READER_NOT_READY",
                    assertThrows(ClusterFailure.class, () -> f.lifecycle.ready(f.readyEvent)).code());
            assertEquals(WorkAdmission.State.STARTING, f.admission.state());
            assertNull(f.storedState.get());
        }
    }

    @Test
    void deadline_blockedReaderCheckCannotDelayDrainCloseOrReviveStoppedInstance() throws Exception {
        try (var f = new Fixture()) {
            f.lifecycle.command("DRAIN");
            f.blockFloor.set(true);
            var heartbeat = f.workers.submit(f.lifecycle::heartbeat);
            assertTrue(f.floorEntered.await(2, TimeUnit.SECONDS));
            assertTrue(f.contextClosed.await(3, TimeUnit.SECONDS));
            f.release.countDown();
            heartbeat.get(2, TimeUnit.SECONDS);
            assertEquals(WorkAdmission.State.STOPPING, f.admission.state());
            assertEquals("STOPPED", f.storedState.get());
        }
    }
}
