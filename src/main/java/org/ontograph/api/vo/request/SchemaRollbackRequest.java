package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 回滚必须声明观察到的当前版本，防止覆盖其他调用方刚发布的映射。
 */
public record SchemaRollbackRequest(@NotNull @Min(1) Long version, @NotNull @Min(1) Long expectedVersion) {
}
