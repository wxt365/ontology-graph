package org.ontograph.metadata.storage;

import java.io.IOException;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.ontograph.metadata.storage.MetadataSizeLimits.*;

/** 复用相同字节数组构造累计预算边界，避免测试实际分配256 MiB。 */
class MetadataSizeLimitsTest {
    @Test void snapshot_countDocumentAndTotal_haveIndependentInclusiveBoundaries() throws Exception {
        var values = new TreeMap<String, byte[]>();
        for (int index = 0; index < SNAPSHOT_DOCUMENTS; index++) values.put("v" + index, new byte[0]);
        MetadataSnapshots.checkBudget(values);
        values.put("overflow", new byte[0]);
        assertTrue(assertThrows(IOException.class, () -> MetadataSnapshots.checkBudget(values))
                .getMessage().contains("10000"));

        values.clear();
        byte[] document = new byte[DOCUMENT_BYTES];
        for (int index = 0; index < 32; index++) values.put("v" + index, document);
        MetadataSnapshots.checkBudget(values);
        values.put("overflow", new byte[1]);
        String error = assertThrows(IOException.class, () -> MetadataSnapshots.checkBudget(values)).getMessage();
        assertTrue(error.contains("限制=268435456字节"));
        assertTrue(error.contains("当前=268435457字节"));

        values.clear();
        values.put("oversized", new byte[DOCUMENT_BYTES + 1]);
        assertTrue(assertThrows(IOException.class, () -> MetadataSnapshots.checkBudget(values))
                .getMessage().contains("限制=8388608字节"));
    }
}
