package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.ontograph.workbench.WorkbenchDocuments;

/**
 * 看板与草稿独立计数，版本冲突时不覆盖当前配置。
 */
public record DashboardSaveRequest(@NotNull @Min(0) Long expectedRevision,
                                   @NotNull WorkbenchDocuments.Dashboard content) {
}
