package org.ontograph.workbench;

import org.ontograph.metadata.SourceRef;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ontograph.metadata.MetadataFailure;
import org.ontograph.metadata.storage.FileReaderFloor;
import org.ontograph.metadata.storage.MetadataMaintenance;
import org.ontograph.metadata.storage.MetadataSnapshots;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 部署门槛与业务迁移包分开，原查询到期、固定引用和幂等恢复合同继续有效。
 */
class FileReaderFloorCompatibilityTest {
    @TempDir
    Path root;

    @Test
    void migration_floorStaysWithDeployment_andExistingTargetPolicyIsPreserved() throws Exception {
        var fixture = MetadataMigrationTest.fixture(root.resolve("state"));
        String token = MetadataMigrationTest.TOKEN;
        MetadataMaintenance.freezeFile(fixture.state(), token);
        Path baseline = root.resolve("baseline"), bundle = root.resolve("bundle"), target = root.resolve("target");
        var expected = MetadataSnapshots.exportFile(fixture.state(), baseline, token);
        FileReaderFloor.enable(fixture.state(), token, QueryHistoryMaintenance.CAPABILITY);
        assertEquals(expected, MetadataSnapshots.exportFile(fixture.state(), bundle, token));
        assertFalse(Files.exists(bundle.resolve("data/.metadata-reader-floor")));
        var approval = new MetadataSnapshots.ImportApproval(expected.digest(), Set.of(SourceRef.CAPABILITY));
        assertEquals(expected, MetadataSnapshots.importFile(bundle, target, token, approval));
        assertEquals(java.util.List.of(SourceRef.CAPABILITY), FileReaderFloor.status(target).requiredCapabilities());
        FileReaderFloor.enable(target, token, QueryHistoryMaintenance.CAPABILITY);
        byte[] floor = Files.readAllBytes(target.resolve(".metadata-reader-floor"));
        assertEquals(expected, MetadataSnapshots.importFile(bundle, target, token, approval));
        assertArrayEquals(floor, Files.readAllBytes(target.resolve(".metadata-reader-floor")));
        MetadataMigrationTest.assertRestored(target, fixture);
        Files.writeString(target.resolve(".metadata-reader-floor"), "{}");
        assertThrows(java.io.IOException.class, () -> MetadataSnapshots.importFile(bundle, target, token, approval));
        assertThrows(MetadataFailure.class, () -> MetadataSnapshots.exportFile(target, root.resolve("rejected"), token));
        assertFalse(Files.exists(root.resolve("rejected")));
    }

    @Test
    void expiration_supportedFloorPreservesPlanDigestFixedRevisionAndIdempotentRecovery() throws Exception {
        var fixture = DatabaseExpirationTest.fixture(root);
        String token = MetadataMigrationTest.TOKEN;
        FileReaderFloor.enable(fixture.state(), token, QueryHistoryMaintenance.CAPABILITY);
        byte[] floor = Files.readAllBytes(fixture.state().resolve(".metadata-reader-floor"));
        var result = MetadataSnapshots.expireFile(fixture.state(), fixture.source(), fixture.planFile(), token,
                fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY));
        assertFalse(result.reused());
        assertEquals(MetadataSnapshots.inspect(fixture.result()), result.snapshot());
        assertTrue(MetadataSnapshots.expireFile(fixture.state(), fixture.source(), fixture.planFile(), token,
                fixture.digest(), Set.of(SourceRef.CAPABILITY, QueryHistoryMaintenance.CAPABILITY)).reused());
        assertArrayEquals(floor, Files.readAllBytes(fixture.state().resolve(".metadata-reader-floor")));
        var store = new WorkbenchStore(fixture.state(), new ObjectMapper());
        assertEquals(1, store.query(MetadataMigrationTest.GRAPH, fixture.query(), 1).revision());
        assertThrows(QueryAssets.RevisionExpired.class, () -> store.query(MetadataMigrationTest.GRAPH, fixture.query(), 2));
        assertTrue(MetadataMaintenance.fileStatus(fixture.state()).frozen());
    }
}
