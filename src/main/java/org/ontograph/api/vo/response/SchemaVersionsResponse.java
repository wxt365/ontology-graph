package org.ontograph.api.vo.response;

import java.util.List;

/**
 * 按版本号倒序分页；游标是排他的版本上界，不返回整页映射以免放大响应。
 */
public record SchemaVersionsResponse(long currentVersion, List<Version> versions, Long nextBeforeVersion) {
    public SchemaVersionsResponse {
        versions = List.copyOf(versions);
    }

    public record Version(long version, boolean current) {
    }
}
