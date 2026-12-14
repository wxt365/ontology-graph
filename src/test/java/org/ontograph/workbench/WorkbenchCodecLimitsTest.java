package org.ontograph.workbench;

import java.io.IOException;
import java.util.Arrays;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.metadata.storage.MetadataSizeLimits;

import static org.junit.jupiter.api.Assertions.*;

class WorkbenchCodecLimitsTest {
    @Test void codec_documentReadAndWrite_shareTheSameBoundary() throws Exception {
        var codec = new WorkbenchCodec(new ObjectMapper());
        var document = new WorkbenchDocuments.Document<>(1, WorkbenchStoreTest.board("{}"));
        byte[] encoded = codec.document(document);
        byte[] exact = Arrays.copyOf(encoded, MetadataSizeLimits.WORKBENCH_DOCUMENT_BYTES);
        Arrays.fill(exact, encoded.length, exact.length, (byte) ' ');
        assertEquals(document, codec.document(exact, WorkbenchDocuments.Dashboard.class));
        assertTrue(assertThrows(IOException.class,
                () -> codec.document(new byte[exact.length + 1], WorkbenchDocuments.Dashboard.class))
                .getMessage().contains("限制=1048576字节"));
        var oversized = new WorkbenchDocuments.Document<>(1, "中".repeat(exact.length / 2));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> codec.document(oversized))
                .getMessage().contains("限制=1048576字节"));
    }

    @Test void codec_revisionAndReportRejectOversizeBeforeJsonParsing() {
        var codec = new WorkbenchCodec(new ObjectMapper());
        byte[] revision = new byte[MetadataSizeLimits.WORKBENCH_REVISION_BYTES + 1];
        assertTrue(assertThrows(IOException.class, () -> codec.query(revision, "id"))
                .getMessage().contains("限制=2097152字节"));
        assertTrue(assertThrows(IOException.class, () -> codec.model(revision, "id"))
                .getMessage().contains("限制=2097152字节"));
        byte[] report = new byte[MetadataSizeLimits.DOCUMENT_BYTES + 1];
        assertTrue(assertThrows(IOException.class, () -> codec.review(report, "publication", "id"))
                .getMessage().contains("限制=8388608字节"));
        assertTrue(assertThrows(IOException.class, () -> codec.report(report, "id", Object.class))
                .getMessage().contains("限制=8388608字节"));
    }
}
