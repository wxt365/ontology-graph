package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

import org.ontograph.workbench.QueryAssets;

/**
 * 查询保存要求当前查询修订及验证映射版本；不携带业务执行结果。
 */
public record QueryAssetSaveRequest(@NotNull @Min(0) Long expectedRevision,
                                    @NotNull @Min(1) Long mappingVersion, @NotNull QueryAssets.Content content) {
}
