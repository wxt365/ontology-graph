package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 候选参数是完整替换值，可移除新修订已经删除的参数；预览不修改卡片。
 */
public record CardUpgradeRequest(@NotNull @Min(1) Long expectedRevision, @NotNull @Min(1) Long revision,
                                 @Size(max = 65536) String parameters, @Min(1) Long mappingVersion,
                                 @Pattern(regexp = "[a-f0-9]{64}") String bindingDigest) {
}
