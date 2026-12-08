package com.localhub.waitlist.dto;

import java.time.LocalDateTime;

/** 供管理员排查的死信摘要，时间为 UTC，不包含消息正文 */
public record AdminWaitlistFailureResponse(
        String id,
        String eventId,
        String sourceQueue,
        String failureCode,
        String exceptionType,
        String brokerReason,
        LocalDateTime deadLetteredAt,
        String eventStatus,
        String publishStatus
) { }
