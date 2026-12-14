package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.ontograph.workbench.WorkbenchDocuments;

/**
 * 首次保存 expectedRevision=0，已有草稿使用读取到的 revision。
 */
public record DraftSaveRequest(@NotNull @Min(0) Long expectedRevision, @NotNull WorkbenchDocuments.Draft content) {
}
