package org.ontograph.metadata;

import org.ontograph.GraphFixtures;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.ontograph.metadata.storage.MetadataSizeLimits;

import static org.junit.jupiter.api.Assertions.*;

class MappingDocumentCodecTest {
    @Test void codec_checksUtf8ByteBoundaryOnReadAndWrite() throws Exception {
        var codec = new MappingDocumentCodec(new ObjectMapper());
        var schema = new Schema(Map.of("V", GraphFixtures.mapping("people", "id", null, null, null, null, Map.of())), Map.of());
        var published = new MappingStore.Published(1, schema);
        byte[] encoded = codec.encode(published);
        byte[] exact = Arrays.copyOf(encoded, MetadataSizeLimits.MAPPING_BYTES);
        Arrays.fill(exact, encoded.length, exact.length, (byte) ' ');
        assertEquals(published, codec.decode(exact));
        byte[] excessive = Arrays.copyOf(exact, exact.length + 1);
        assertTrue(assertThrows(IOException.class, () -> codec.decode(excessive))
                .getMessage().contains("限制=4194304字节"));
        // 编码阶段按UTF-8字节数拒绝，不能以Java字符数判断中文字段的大小。
        var wide = new Schema(Map.of("中".repeat(MetadataSizeLimits.MAPPING_BYTES / 2),
                schema.vertices().get("V")), Map.of());
        assertTrue(assertThrows(IOException.class, () -> codec.encode(new MappingStore.Published(1, wide)))
                .getMessage().contains("限制=4194304字节"));
    }
}
