package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 使用结果的完整身份定位节点；不要求将身份键公开为业务属性。
 */
public record ElementLookupRequest(@NotNull @Min(1) Long mappingVersion,
                                   @NotBlank @Size(max = 700000) String elementId,
                                   @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String label) {
}
