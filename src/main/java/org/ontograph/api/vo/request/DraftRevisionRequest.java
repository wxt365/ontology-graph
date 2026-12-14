package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 草稿操作必须携带读取到的修订，不能在并发编辑后改用最新内容。
 */
public record DraftRevisionRequest(@NotNull @Min(1) Long draftRevision) {
}
