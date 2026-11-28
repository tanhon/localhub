package com.localhub.outbox.dto;

import com.localhub.common.text.TextNormalizer;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * 人工重试请求，不接收管理员身份或事件payload
 */
public record RetryOutboxEventRequest(
        @NotNull(message = "重试请求ID不能为空")
        UUID requestId,

        @NotBlank(message = "重试理由不能为空")
        @Size(max = 200, message = "重试理由不能超过200个字符")
        String reason
) {

    public RetryOutboxEventRequest {
        reason = TextNormalizer.trimToNull(reason);
    }

}
