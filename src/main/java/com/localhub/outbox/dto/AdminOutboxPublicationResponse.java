package com.localhub.outbox.dto;

import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;

import java.time.LocalDateTime;

/** 管理端发布进度，不暴露消息正文或内部领取标识 */
public record AdminOutboxPublicationResponse(
        String id,
        OutboxEventType eventType,
        OutboxPublishStatus publishStatus,
        Long publishAttemptCount,
        String publishLastError,
        LocalDateTime nextPublishAt,
        LocalDateTime updatedAt
) {
}
