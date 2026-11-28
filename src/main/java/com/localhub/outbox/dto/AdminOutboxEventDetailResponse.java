package com.localhub.outbox.dto;

import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;

import java.time.LocalDateTime;

/** 按事件 ID 查询处理和发布状态，时间为 UTC。 */
public record AdminOutboxEventDetailResponse(
        String id,
        OutboxEventType eventType,
        String dedupKey,
        Long sessionId,
        OutboxEventStatus status,
        Integer retryCount,
        String lastError,
        LocalDateTime nextRetryAt,
        LocalDateTime processedAt,
        OutboxPublishStatus publishStatus,
        Long publishAttemptCount,
        String publishLastError,
        LocalDateTime nextPublishAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
