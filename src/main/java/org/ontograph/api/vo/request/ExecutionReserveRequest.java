package org.ontograph.api.vo.request;

import jakarta.validation.constraints.*;

/**
 * 预留绑定本图的精确只读执行路径；业务请求仍使用原接口及请求体。
 */
public record ExecutionReserveRequest(@NotBlank @Size(max = 512) String path) {
}
