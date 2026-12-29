package org.ontograph.metadata;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.ontograph.metadata.MappingStore.Published;
import org.ontograph.metadata.storage.MetadataSizeLimits;

/**
 * 版本映射文档的严格编解码；检查物理来源及发布关联，不接触文件、事务或Doris连接。
 */
final class MappingDocumentCodec {
    static final int MAX_MAPPING_BYTES = MetadataSizeLimits.MAPPING_BYTES;
    private final ObjectMapper json;

    MappingDocumentCodec(ObjectMapper json) {
        this.json = Schema.strictMapper(json);
    }

    byte[] encode(Published published) throws IOException {
        byte[] bytes = json.writeValueAsBytes(published);
        MetadataSizeLimits.checkRead(bytes, MAX_MAPPING_BYTES, "映射文档");
        return bytes;
    }

    Published decode(byte[] bytes) throws IOException {
        if (bytes == null) return null;
        MetadataSizeLimits.checkRead(bytes, MAX_MAPPING_BYTES, "映射文档");
        try {
            var published = json.readValue(bytes, Published.class);
            try {
                if (published == null || published.version() < 1)
                    throw new IllegalArgumentException("映射版本必须为正整数");
                Schema.validate(published.schema());
                if (published.publication() != null) {
                    SchemaPublication.validate(published.publication());
                    if (published.publication().expectedVersion() == Long.MAX_VALUE
                            || published.version() != published.publication().expectedVersion() + 1)
                        throw new IllegalArgumentException("发布关联的基准版本与映射版本不一致");
                }
            } catch (SourceRef.MissingLocation error) {
                throw SourceFailure.incomplete();
            } catch (IllegalArgumentException error) {
                throw new IOException("本地映射文件不合法", error);
            }
            return published;
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IOException("本地映射 JSON 损坏", error);
        }
    }
}
