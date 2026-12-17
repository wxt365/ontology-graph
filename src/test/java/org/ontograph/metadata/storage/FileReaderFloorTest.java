package org.ontograph.metadata.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MappingStore;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.observability.MetadataHealthIndicator;
import org.ontograph.workbench.QueryHistoryMaintenance;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 只使用独立临时FILE状态；同时验证已构造存储不能用旧校验结果绕过门槛。
 */
class FileReaderFloorTest {
    @TempDir
    Path root;
    private static final String TOKEN = "f3bf0441-7cc9-42e0-b767-6677e789943d";
    private static final String CAPABILITY = QueryHistoryMaintenance.CAPABILITY;
    private static final String VALID = "{\"format\":1,\"requiredCapabilities\":[\"" + CAPABILITY + "\"]}";

    private Path marker() {
        return root.resolve(FileReaderFloor.MARKER);
    }

    @Test
    void enable_additionalCapabilityPreservesPreviousRequirementAndIdempotency() throws Exception {
        MetadataMaintenance.freezeFile(root, TOKEN);
        FileReaderFloor.enable(root, TOKEN, CAPABILITY);
        String algorithm = org.ontograph.workbench.ReachabilityAssets.CAPABILITY;
        var added = FileReaderFloor.enable(root, TOKEN, algorithm);
        assertFalse(added.reused());
        assertEquals(List.of(CAPABILITY, algorithm), added.floor().requiredCapabilities());
        assertTrue(FileReaderFloor.enable(root, TOKEN, algorithm).reused());
        assertTrue(FileReaderFloor.enable(root, TOKEN, CAPABILITY).reused());
        assertEquals(added.floor(), FileReaderFloor.status(root));
    }

    @Test
    void status_absentMarkerKeepsLegacyContract_andDoesNotCreateState() throws Exception {
        assertEquals(new FileReaderFloor.Status(false, 1, List.of()), FileReaderFloor.status(root));
        FileReaderFloor.verify(root.resolve("not-created"));
        assertFalse(Files.exists(root.resolve("not-created")));
        try (var files = Files.list(root)) {
            assertEquals(0, files.count());
        }
        var documents = new MetadataDocuments(root, null);
        documents.write(new DocumentKey("sample.json"), new byte[]{1});
        assertArrayEquals(new byte[]{1}, documents.read(new DocumentKey("sample.json"), 100));
        assertFalse(Files.exists(marker()));
    }

    @Test
    void enable_requiresMatchingFreeze_andIsDurableIdempotentWithoutChangingDocuments() throws Exception {
        Files.writeString(root.resolve("sample.json"), "unchanged-business-body");
        assertThrows(IllegalStateException.class, () -> FileReaderFloor.enable(root, TOKEN, CAPABILITY));
        assertFalse(Files.exists(marker()));
        MetadataMaintenance.freezeFile(root, TOKEN);
        assertThrows(IllegalStateException.class, () -> FileReaderFloor.enable(root, UUID.randomUUID().toString(), CAPABILITY));
        assertThrows(IllegalArgumentException.class, () -> FileReaderFloor.enable(root, "invalid", CAPABILITY));
        assertThrows(IllegalArgumentException.class, () -> FileReaderFloor.enable(root, TOKEN, "future-reader"));
        assertFalse(Files.exists(marker()));
        var enabled = FileReaderFloor.enable(root, TOKEN, CAPABILITY);
        assertFalse(enabled.reused());
        assertTrue(enabled.floor().enabled());
        assertEquals(List.of(CAPABILITY), enabled.floor().requiredCapabilities());
        byte[] original = Files.readAllBytes(marker());
        assertTrue(FileReaderFloor.enable(root, TOKEN, CAPABILITY).reused());
        assertArrayEquals(original, Files.readAllBytes(marker()));
        assertEquals("unchanged-business-body", Files.readString(root.resolve("sample.json")));
        assertTrue(MetadataMaintenance.fileStatus(root).frozen());
        MetadataMaintenance.thawFile(root, TOKEN);
        assertTrue(FileReaderFloor.status(root).enabled());
        assertFalse(MetadataMaintenance.fileStatus(root).frozen());
    }

    @Test
    void verify_malformedUnknownDuplicateAndOversizedRequirementsNeverDowngrade() throws Exception {
        for (String invalid : List.of("", "null", "[]", "{}", VALID + "{}",
                "{\"format\":2,\"requiredCapabilities\":[\"" + CAPABILITY + "\"]}",
                "{\"format\":\"1\",\"requiredCapabilities\":[\"" + CAPABILITY + "\"]}",
                "{\"format\":1.0,\"requiredCapabilities\":[\"" + CAPABILITY + "\"]}",
                "{\"format\":1,\"requiredCapabilities\":[]}",
                "{\"format\":1,\"requiredCapabilities\":null}",
                "{\"format\":1,\"requiredCapabilities\":[1]}",
                "{\"format\":1,\"requiredCapabilities\":[null]}",
                "{\"format\":1,\"requiredCapabilities\":[\"future-private-reader\"]}",
                VALID.replace("1,", "1,\"format\":1,"),
                VALID.replace("]", ",\"" + CAPABILITY + "\"]"),
                VALID.replace("}", ",\"ignored\":true}"), " ".repeat(8193))) {
            Files.writeString(marker(), invalid);
            var error = assertThrows(MetadataFailure.class, () -> FileReaderFloor.verify(root));
            assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, error.reason());
            assertFalse(error.getMessage().contains(root.toString()));
            assertFalse(error.getMessage().contains("future-private-reader"));
            assertEquals(invalid, Files.readString(marker()));
        }
        Files.writeString(marker(), VALID);
        assertDoesNotThrow(() -> FileReaderFloor.verify(root));
    }

    @Test
    void verify_symlinkDanglingLinkAndDirectoryAreRejected_withoutReadingOrReplacingTarget() throws Exception {
        Path actual = root.resolve("other");
        Files.writeString(actual, VALID);
        Files.createSymbolicLink(marker(), actual);
        assertThrows(MetadataFailure.class, () -> FileReaderFloor.verify(root));
        MetadataMaintenance.freezeFile(root, TOKEN);
        assertThrows(IOException.class, () -> FileReaderFloor.enable(root, TOKEN, CAPABILITY));
        assertEquals(VALID, Files.readString(actual));
        Files.delete(marker());
        Files.createSymbolicLink(marker(), root.resolve("missing"));
        assertThrows(MetadataFailure.class, () -> FileReaderFloor.verify(root));
        Files.delete(marker());
        Files.createDirectory(marker());
        assertThrows(MetadataFailure.class, () -> FileReaderFloor.verify(root));
        Path alias = root.resolve("alias");
        Files.createSymbolicLink(alias, root);
        assertThrows(IOException.class, () -> FileReaderFloor.enable(alias, TOKEN, CAPABILITY));
    }

    @Test
    void operations_alreadyConstructedStoreRechecksAllAccess_andCannotThawOrStartWithUnknownFloor() throws Exception {
        var documents = new MetadataDocuments(root, null);
        var key = new DocumentKey("sample.json");
        documents.write(key, new byte[]{1});
        MetadataMaintenance.freezeFile(root, TOKEN);
        FileReaderFloor.enable(root, TOKEN, CAPABILITY);
        assertArrayEquals(new byte[]{1}, documents.read(key, 100));
        Files.writeString(marker(), VALID.replace(CAPABILITY, "future-private-reader"));
        for (org.junit.jupiter.api.function.Executable access : List.<org.junit.jupiter.api.function.Executable>of(
                () -> documents.read(key, 100), () -> documents.readBatch(List.of(key), 100),
                () -> documents.write(key, new byte[]{2}), () -> documents.exists(key),
                () -> documents.isDirectory(DocumentKey.ROOT), () -> documents.entries(DocumentKey.ROOT, true),
                () -> documents.uuidNames(new DocumentKey(".workbench/queries/sample"), null, 1),
                () -> documents.graphNames(DocumentStorage.GraphListing.PUBLISHED, null, 1),
                () -> documents.createDirectories(new DocumentKey(".history/sample")),
                () -> MetadataMaintenance.writer(root), () -> MetadataMaintenance.thawFile(root, TOKEN),
                () -> new MappingStore(root, new ObjectMapper())))
            assertEquals(MetadataFailure.Reason.STORE_UNAVAILABLE, assertThrows(MetadataFailure.class, access).reason());
        assertTrue(MetadataMaintenance.fileStatus(root).frozen());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(root.resolve("sample.json")));
        Files.writeString(marker(), VALID);
        assertArrayEquals(new byte[]{1}, documents.read(key, 100));
    }

    @Test
    void enable_pendingMaintenanceAndConcurrentOwnerDoNotCreateOrOverwriteFloor() throws Exception {
        MetadataMaintenance.freezeFile(root, TOKEN);
        Files.writeString(root.resolve(FileQueryExpiration.MARKER), "{}");
        assertEquals(MetadataFailure.Reason.STORE_FROZEN,
                assertThrows(MetadataFailure.class, () -> FileReaderFloor.enable(root, TOKEN, CAPABILITY)).reason());
        assertFalse(Files.exists(marker()));
        Files.delete(root.resolve(FileQueryExpiration.MARKER));
        try (var held = MetadataMaintenance.exclusive(root); var worker = Executors.newSingleThreadExecutor()) {
            var result = worker.submit(() -> assertThrows(MetadataFailure.class, () -> FileReaderFloor.enable(root, TOKEN, CAPABILITY)));
            assertEquals(MetadataFailure.Reason.STORE_BUSY, result.get(3, TimeUnit.SECONDS).reason());
            assertFalse(Files.exists(marker()));
        }
        Files.writeString(marker(), VALID.replace(CAPABILITY, "future-reader"));
        byte[] original = Files.readAllBytes(marker());
        assertThrows(IllegalArgumentException.class, () -> FileReaderFloor.enable(root, TOKEN, CAPABILITY));
        assertArrayEquals(original, Files.readAllBytes(marker()));
    }

    @Test
    void health_springUsesConfiguredFileRoot_andNeverExposesRequirementOrPath() throws Exception {
        Files.writeString(marker(), VALID.replace(CAPABILITY, "future-private-reader"));
        new ApplicationContextRunner().withBean(MetadataStorage.class, ReaderAdmissionFixture::file)
                .withUserConfiguration(MetadataHealthIndicator.class).withPropertyValues("graph.state-dir=" + root)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var health = context.getBean(MetadataHealthIndicator.class).health();
                    assertEquals("DOWN", health.getStatus().getCode());
                    assertTrue(health.getDetails().isEmpty());
                    assertFalse(health.toString().contains("future-private-reader"));
                    assertFalse(health.toString().contains(root.toString()));
                    Files.writeString(marker(), VALID);
                    assertEquals("UP", context.getBean(MetadataHealthIndicator.class).health().getStatus().getCode());
                });
    }

    @Test
    void cli_statusAndExplicitEnableKeepStructuredOutputWithoutBusinessContent() throws Exception {
        MetadataMaintenance.freezeFile(root, TOKEN);
        PrintStream original = System.out;
        var bytes = new ByteArrayOutputStream();
        try (var output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            MetadataMigration.main(new String[]{"file-reader-floor-status", root.toString()});
            MetadataMigration.main(new String[]{"file-reader-floor-enable", root.toString(), TOKEN, CAPABILITY});
            MetadataMigration.main(new String[]{"file-reader-floor-enable", root.toString(), TOKEN, CAPABILITY});
        } finally {
            System.setOut(original);
        }
        var lines = bytes.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("\"enabled\":false"));
        assertTrue(lines.get(1).contains("\"reused\":false"));
        assertTrue(lines.get(2).contains("\"reused\":true"));
        for (String line : lines) {
            assertTrue(line.startsWith("METADATA_MIGRATION "));
            assertFalse(line.contains(TOKEN));
            assertFalse(line.contains(root.toString()));
        }
        assertThrows(IllegalArgumentException.class, () -> MetadataMigration.main(new String[]{"file-reader-floor-status"}));
    }
}
