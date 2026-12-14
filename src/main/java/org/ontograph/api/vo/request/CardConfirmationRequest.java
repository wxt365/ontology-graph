package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 确认只写入当前卡片与当前映射摘要，使用看板revision防止覆盖并发编辑。
 */
public record CardConfirmationRequest(@NotNull @Min(1) Long expectedRevision, @NotNull @Min(1) Long mappingVersion,
                                      @NotBlank @Pattern(regexp = "[a-f0-9]{64}") String bindingDigest,
                                      @Size(max = 65536) String parameters) {
}
