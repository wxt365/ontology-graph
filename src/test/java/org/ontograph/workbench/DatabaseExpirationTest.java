package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.storage.MetadataDatabase;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 共享库应用与离线构建共用计划校验；拒绝参数不能触发任何数据库调用。
 */
class DatabaseExpirationTest {
    @TempDir
    Path root;

    record Fixture(Path state, Path source, Path planFile, Path result, String query, String digest) {
    }

    static Fixture fixture(Path root) throws Exception {
        var original = MetadataMigrationTest.fixture(root.resolve("state"));
        var store = new WorkbenchStore(original.state(), new ObjectMapper());
        var head = store.query(MetadataMigrationTest.GRAPH, original.query());
        for (int revision = 2; revision < 4; revision++) {
            store.query(MetadataMigrationTest.GRAPH, original.query(), revision, head.content(), head.validation());
        }
        MetadataMaintenance.freezeFile(original.state(), MetadataMigrationTest.TOKEN);
        Path source = root.resolve("source");
        MetadataSnapshots.exportFile(original.state(), source, MetadataMigrationTest.TOKEN);
        Path planFile = root.resolve("plan.json");
        var plan = MetadataSnapshots.expirationPlan(source, planFile, 1,
                UUID.randomUUID().toString(), "2026-12-13T00:00:00Z");
        assertEquals(2, plan.specification().replacements().size());
        Path result = root.resolve("result");
        MetadataSnapshots.expire(source, planFile, result, plan.digest());
        return new Fixture(original.state(), source, planFile, result, original.query(), plan.digest());
    }

    static Map<String, byte[]> files(Path root) throws IOException {
        var result = new TreeMap<String, byte[]>();
        try (var paths = Files.walk(root)) {
            for (var path : paths.filter(Files::isRegularFile).toList()) {
                result.put(root.relativize(path).toString(), Files.readAllBytes(path));
            }
        }
        return result;
    }

    static void assertBytes(Map<String, byte[]> expected, Map<String, byte[]> actual) {
        assertEquals(expected.keySet(), actual.keySet());
        expected.forEach((key, value) -> assertTrue(Arrays.equals(value, actual.get(key)), key));
    }

    @Test
    void apply_invalidDigestAndCapabilities_neverConnectsAndPreservesFiles() throws Exception {
        var fixture = fixture(root);
        var original = files(root);
        var source = mock(DataSource.class);
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3);
        assertThrows(IOException.class, () -> MetadataSnapshots.expireDatabase(database,
                fixture.source(), fixture.planFile(), MetadataMigrationTest.TOKEN, "0".repeat(64),
                Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        for (var capabilities : java.util.List.of(Set.<String>of(), Set.of("unknown-reader"))) {
            assertThrows(IOException.class, () -> MetadataSnapshots.expireDatabase(database,
                    fixture.source(), fixture.planFile(), MetadataMigrationTest.TOKEN, fixture.digest(), capabilities));
        }
        verifyNoInteractions(source);
        assertBytes(original, files(root));
    }

    @Test
    void apply_changedSourcePlanOrMalformedPlan_neverConnects() throws Exception {
        var fixture = fixture(root);
        var source = mock(DataSource.class);
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3);
        var json = new ObjectMapper();
        var changed = json.readTree(fixture.planFile().toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.get("specification")).put("keepLatest", 2);
        Files.write(fixture.planFile(), json.writeValueAsBytes(changed));
        assertThrows(IOException.class, () -> MetadataSnapshots.expireDatabase(database,
                fixture.source(), fixture.planFile(), MetadataMigrationTest.TOKEN, fixture.digest(),
                Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        Files.writeString(fixture.planFile(), "null");
        assertThrows(IOException.class, () -> MetadataSnapshots.expireDatabase(database,
                fixture.source(), fixture.planFile(), MetadataMigrationTest.TOKEN, fixture.digest(),
                Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)));
        verifyNoInteractions(source);
    }

    @Test
    void apply_invalidToken_neverConnects() throws Exception {
        var source = mock(DataSource.class);
        var database = new MetadataDatabase(source, MetadataDatabase.Dialect.POSTGRESQL, 3);
        assertThrows(IllegalArgumentException.class, () -> MetadataSnapshots.expireDatabase(database,
                root.resolve("absent"), root.resolve("absent-plan"), "invalid", "0".repeat(64), Set.of()));
        verifyNoInteractions(source);
    }
}
