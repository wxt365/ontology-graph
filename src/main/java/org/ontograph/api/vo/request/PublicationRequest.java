package org.ontograph.api.vo.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * 发布只引用已冻结修订；图、标识和修订的绑定不能随重试改变。
 */
public record PublicationRequest(@NotBlank @Pattern(regexp = "[0-9a-f]{64}") String modelRevision,
                                 @Pattern(regexp = "[0-9a-f]{64}") String reviewDigest, Boolean acknowledgeImpact) {
    public PublicationRequest(String modelRevision) {
        this(modelRevision, null, null);
    }
}
