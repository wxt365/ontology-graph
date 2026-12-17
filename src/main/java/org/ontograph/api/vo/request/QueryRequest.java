package org.ontograph.api.vo.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * HTTP查询输入。普通MATCH只接受数值、字符串及IN一维列表；
 * 固定CALL过程的options对象由独立参数合同校验，不放宽普通查询参数。
 */
public record QueryRequest(
        @NotBlank(message = "不能为空")
        @Size(max = 65536, message = "最多允许 65536 个字符")
        String cypher,
        Map<String, Object> parameters) {
}
