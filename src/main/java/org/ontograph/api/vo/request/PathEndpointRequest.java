package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 同一图版本中的不透明顶点身份；label可用于限定所选子标签。
 */
public record PathEndpointRequest(@NotBlank @Size(max = 700000) String elementId,
                                  @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String label) {
}
