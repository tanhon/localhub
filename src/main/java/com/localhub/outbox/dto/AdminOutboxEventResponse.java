package com.localhub.outbox.dto;

import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;

import java.time.LocalDateTime;


/**
 *  管理端事件排查信息，不返回原始{@code payload}，时间字段按UTC标准
 *
 * @param id 事件ID
 * @param eventType 事件类型
 * @param dedupKey 重复标识
 * @param status 事件状态
 * @param retryCount 已记录的处理失败次数
 * @param lastError 最后尝试出现的错误摘要
 * @param nextRetryAt 最早允许的处理时间，DEAD状态不会据此自动重试
 * @param createdAt 事件创建时间
 * @param updatedAt  最新更新时间
 */
public record AdminOutboxEventResponse(
        String id,
        OutboxEventType eventType,
        String dedupKey,
        OutboxEventStatus status,
        Integer retryCount,
        String lastError,
        LocalDateTime nextRetryAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {



}
