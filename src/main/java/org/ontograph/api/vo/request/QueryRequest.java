package org.ontograph.api.vo.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * HTTP 查询输入。参数支持数值、字符串及仅用于 IN 的一维列表，由编译器校验类型和规模。
 */
public record QueryRequest(
        @NotBlank(message = "不能为空")
        @Size(max = 65536, message = "最多允许 65536 个字符")
        String cypher,
        Map<String, Object> parameters) {
}
