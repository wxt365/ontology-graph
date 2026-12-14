package org.ontograph.api.vo.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.ontograph.quality.DataQuality;

/**
 * 沿用已发布质量检查的范围、规则和预算，报告改为绑定草稿修订。
 */
public record DraftQualityRequest(@NotNull @Min(1) Long draftRevision, @Valid QualityCheckRequest options) {
    public DataQuality.Options qualityOptions() {
        return options == null ? new DataQuality.Options(null, null, null, 5000, 5, 128) : options.options();
    }
}
