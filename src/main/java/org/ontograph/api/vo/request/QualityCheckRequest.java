package org.ontograph.api.vo.request;

import java.util.List;

import jakarta.validation.constraints.*;

import org.ontograph.quality.DataQuality.Rule;
import org.ontograph.quality.DataQuality;

/**
 * 显式质量检查的范围和预算。null 列表选择全部，空标签列表不选择该类元素。
 */
public record QualityCheckRequest(
        @Size(max = 256) List<@NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String> vertices,
        @Size(max = 256) List<@NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z_0-9]*") String> edges,
        @Size(min = 1, max = 5) List<@NotNull Rule> checks,
        @Min(100) @Max(60000) Integer timeoutMs,
        @Min(0) @Max(20) Integer maxExamples,
        @Min(1) @Max(512) Integer maxChecks) {
    public DataQuality.Options options() {
        return new DataQuality.Options(vertices, edges, checks, timeoutMs == null ? 5000 : timeoutMs,
                maxExamples == null ? 5 : maxExamples, maxChecks == null ? 128 : maxChecks);
    }
}
