package org.ontograph.workbench;

import java.io.IOException;
import java.time.Instant;

import org.ontograph.metadata.SchemaPublication;

/**
 * 历史槽位保存完整修订或到期凭据；空槽位始终代表异常缺失，不能推断为到期。
 */
record QueryHistoryRecord(QueryAssets.Revision value, Expiration expired) {
    QueryHistoryRecord {
        if ((value == null) == (expired == null)) {
            throw new IllegalArgumentException("历史记录必须且只能包含完整修订或到期凭据");
        }
    }

    /**
     * 原摘要保留来源证据，不保留SQL、参数、名称或映射正文，也不继续固定旧映射。
     */
    record Expiration(int format, String id, long revision, String originalChecksum,
                      String expiredAt, String retentionId) {
        void validate(String expectedId) {
            SchemaPublication.validateId(id);
            SchemaPublication.validateId(retentionId);
            if (format != 1 || !id.equals(expectedId) || revision < 1
                    || originalChecksum == null || !originalChecksum.matches("[0-9a-f]{64}")
                    || expiredAt == null || expiredAt.length() > 64) {
                throw new IllegalArgumentException("查询到期凭据的格式、身份或原摘要不合法");
            }
            Instant.parse(expiredAt);
        }
    }

    long revision() {
        return value == null ? expired.revision() : value.revision();
    }

    void requireRevision(long expected) throws IOException {
        if (revision() != expected) throw new IOException("查询历史修订与路径不一致");
    }

    QueryAssets.Revision requireValue() {
        if (expired != null) throw new QueryAssets.RevisionExpired();
        return value;
    }
}
