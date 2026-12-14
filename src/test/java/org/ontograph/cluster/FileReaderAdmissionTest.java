package org.ontograph.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.storage.FileReaderFloor;
import org.ontograph.metadata.storage.ReaderAdmissionFixture;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 实际FILE与定时调度，不连接数据库、不启动HTTP/Bolt或更改业务文档。
 */
class FileReaderAdmissionTest {
    @TempDir
    Path root;
    private static final String VALID = "{\"format\":1,\"requiredCapabilities\":[\"query-history-expiration-v1\"]}";

    static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), "FILE准入状态未在观察窗口内变化");
    }

    @Test
    void ready_fileUsesConfiguredRoot_andStartsClosedUntilFirstCheck() throws Exception {
        Files.writeString(root.resolve(".metadata-reader-floor"), "{}");
        new ApplicationContextRunner().withBean(org.ontograph.metadata.storage.MetadataStorage.class, ReaderAdmissionFixture::file)
                .withUserConfiguration(WorkAdmission.class, StandaloneReaderLifecycle.class)
                .withPropertyValues("graph.state-dir=" + root).run(context -> {
                    assertNull(context.getStartupFailure());
                    var gate = context.getBean(WorkAdmission.class);
                    var lifecycle = context.getBean(StandaloneReaderLifecycle.class);
                    assertEquals(WorkAdmission.State.STARTING, gate.state());
                    assertFalse(gate.accepting());
                    assertTrue(lifecycle.enabled());
                    lifecycle.ready(StandaloneReaderLifecycleTest.ready(true));
                    assertEquals(WorkAdmission.State.UNAVAILABLE, gate.state());
                    Files.writeString(root.resolve(".metadata-reader-floor"), VALID);
                    lifecycle.check();
                    assertTrue(gate.accepting());
                });
    }

    @Test
    void scheduledCheck_absentLegacyFloorIsCompatible_thenRejectsMalformedUnknownAndMissingRequirements() throws Exception {
        try (var storage = ReaderAdmissionFixture.file()) {
            var gate = new WorkAdmission(WorkAdmissionTest.disabled(), storage);
            var lifecycle = new StandaloneReaderLifecycle(WorkAdmissionTest.disabled(), storage,
                    new ReaderAdmissionProperties(100, 15000), gate, root);
            try {
                assertFalse(gate.accepting());
                lifecycle.ready(StandaloneReaderLifecycleTest.ready(true));
                assertTrue(gate.accepting());
                try (var paths = Files.list(root)) {
                    assertEquals(0, paths.count());
                }
                Path marker = root.resolve(".metadata-reader-floor");
                for (String invalid : java.util.List.of("{}", VALID.replace("query-history-expiration-v1", "future-reader"),
                        "{\"format\":1,\"requiredCapabilities\":[]}")) {
                    Files.writeString(marker, invalid);
                    await(() -> gate.state() == WorkAdmission.State.UNAVAILABLE);
                    assertFalse(gate.accepting());
                    Files.writeString(marker, VALID);
                    await(gate::accepting);
                }
                gate.drain();
                Files.writeString(marker, "{}");
                lifecycle.check();
                assertEquals(WorkAdmission.State.DRAINING, gate.state());
                Files.writeString(marker, VALID);
                lifecycle.check();
                assertEquals(WorkAdmission.State.DRAINING, gate.state());
                assertFalse(gate.accepting());
            } finally {
                lifecycle.close();
            }
            lifecycle.check();
            lifecycle.ready(StandaloneReaderLifecycleTest.ready(true));
            assertEquals(WorkAdmission.State.STOPPING, gate.state());
        }
    }

    @Test
    void lease_fileUsesBothClocks_andExpiredEvidenceCannotAdmitNewWork() {
        try (var storage = ReaderAdmissionFixture.file()) {
            var gate = new WorkAdmission(WorkAdmissionTest.disabled(), storage);
            gate.readerVerifiedAt(100, System.nanoTime() - TimeUnit.SECONDS.toNanos(1), System.currentTimeMillis());
            assertFalse(gate.accepting());
            assertEquals(WorkAdmission.State.UNAVAILABLE, gate.state());
            gate.readerVerifiedAt(100, System.nanoTime(), System.currentTimeMillis() - 1000);
            assertFalse(gate.accepting());
            gate.readerVerifiedAt(15000, System.nanoTime(), System.currentTimeMillis());
            assertTrue(gate.accepting());
            gate.stop();
            gate.readerVerifiedAt(15000, System.nanoTime(), System.currentTimeMillis());
            assertEquals(WorkAdmission.State.STOPPING, gate.state());
        }
    }

    @Test
    void check_directoryAndSymbolicLinkRemainUnavailable_andMonitorNeverRewritesFloor() throws Exception {
        try (var storage = ReaderAdmissionFixture.file()) {
            var gate = new WorkAdmission(WorkAdmissionTest.disabled(), storage);
            var lifecycle = new StandaloneReaderLifecycle(WorkAdmissionTest.disabled(), storage,
                    new ReaderAdmissionProperties(100, 15000), gate, root);
            Path marker = root.resolve(".metadata-reader-floor");
            Files.createDirectory(marker);
            try {
                lifecycle.ready(StandaloneReaderLifecycleTest.ready(true));
                assertFalse(gate.accepting());
                Files.delete(marker);
                Path contents = root.resolve("requirements");
                Files.writeString(contents, VALID);
                Files.createSymbolicLink(marker, contents);
                lifecycle.check();
                assertFalse(gate.accepting());
                assertEquals(VALID, Files.readString(contents));
                assertTrue(Files.isSymbolicLink(marker));
                assertThrows(org.ontograph.metadata.MetadataFailure.class, () -> FileReaderFloor.verify(root));
            } finally {
                lifecycle.close();
            }
        }
    }
}
