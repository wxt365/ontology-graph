package org.ontograph.api.vo.request;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.ontograph.exploration.NeighborExpansion;

/**
 * 按跳数查找一条最短路径；最大跳数0保留同身份端点的零跳合同。
 */
public record PathRequest(@NotNull @Min(1) Long mappingVersion, @NotNull @Valid PathEndpointRequest start,
                          @NotNull @Valid PathEndpointRequest finish, @NotNull NeighborExpansion.Direction direction,
                          @Size(max = 32) List<@NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String> relationshipTypes,
                          @NotNull @Min(0) Integer maxHops) {
}
