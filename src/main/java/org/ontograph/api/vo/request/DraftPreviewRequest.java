package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

import org.ontograph.quality.DataQuality;

/**
 * 有界点/边样例，不接受任意 Cypher 或 SQL。
 */
public record DraftPreviewRequest(@NotNull @Min(1) Long draftRevision, @NotNull DataQuality.Target target,
                                  @NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]{0,127}") String label,
                                  @Min(1) @Max(100) Integer limit) {
}
