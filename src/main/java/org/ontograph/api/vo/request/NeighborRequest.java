package org.ontograph.api.vo.request;

import java.util.List;

import jakarta.validation.constraints.*;

import org.ontograph.exploration.NeighborExpansion;

/**
 * 按边分页；游标绑定全部探索条件，limit省略时20。
 */
public record NeighborRequest(@NotNull @Min(1) Long mappingVersion, @NotBlank @Size(max = 700000) String elementId,
                              @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String label,
                              @NotNull NeighborExpansion.Direction direction,
                              @Size(max = 128) List<@NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String> relationshipTypes,
                              @Min(1) @Max(100) Integer limit, @Size(max = 700000) String cursor) {
}
