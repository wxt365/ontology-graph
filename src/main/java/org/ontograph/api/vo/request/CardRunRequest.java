package org.ontograph.api.vo.request;

import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Min;

/**
 * 本次参数覆盖卡片保存值，最终仍按所绑定查询修订的参数合同检查。
 */
public record CardRunRequest(@Size(max = 65536) String parameters, @Min(1) Long expectedRevision) {
}
