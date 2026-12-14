package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 参数采用JSON原文保留精度；acceptedBinding仅对本次明确试跑的映射摘要有效。
 */
public record QueryAssetRunRequest(@NotNull @Min(1) Long revision, @NotNull @Min(1) Long mappingVersion,
                                   @Size(max = 65536) String parameters,
                                   @Pattern(regexp = "[a-f0-9]{64}") String acceptedBinding) {
}
