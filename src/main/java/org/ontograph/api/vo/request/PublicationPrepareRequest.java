package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 冻结调用方已经保存的草稿，不允许发布时改读其他 revision。
 */
public record PublicationPrepareRequest(@NotNull @Min(1) Long draftRevision) {
}
