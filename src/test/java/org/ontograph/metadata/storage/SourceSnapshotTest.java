package org.ontograph.metadata.storage;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.ontograph.metadata.SourceRef;

import static org.junit.jupiter.api.Assertions.*;

class SourceSnapshotTest {
    @Test
    void onlyHistoricalOrDraftSourceStillRequiresReader() throws Exception {
        var files = new TreeMap<String, byte[]>();
        files.put("sample.json", """
                {"schema":{"vertices":{"A":{"table":"entity","properties":{
                "database":"db","catalog":"src","properties":"p","table":"name"}}}}}
                """.getBytes(StandardCharsets.UTF_8));
        assertFalse(MetadataSnapshots.manifest(files).requiredCapabilities().contains(SourceRef.CAPABILITY));
        for (var key : List.of(".history/sample/1.json", ".workbench/drafts/sample.json")) {
            files.put(key, """
                    {"content":{"schema":{"vertices":{"A":{"catalog":"internal","database":"db_a",
                    "table":"entity","properties":{}}}}}}
                    """.getBytes(StandardCharsets.UTF_8));
            assertTrue(MetadataSnapshots.manifest(files).requiredCapabilities().contains(SourceRef.CAPABILITY));
            files.remove(key);
        }
        files.put(".workbench/drafts/sample.json", """
                {"content":{"logical":{"vertices":{"x":{"catalog":"internal","database":"db_a",
                "details":{},"table":null}}}}}
                """.getBytes(StandardCharsets.UTF_8));
        assertTrue(MetadataSnapshots.manifest(files).requiredCapabilities().contains(SourceRef.CAPABILITY));
    }
}
