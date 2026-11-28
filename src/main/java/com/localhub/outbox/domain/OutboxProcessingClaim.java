package com.localhub.outbox.domain;

/** 本地通知的领取凭证，结果只能回写到同一次尝试。 */
public record OutboxProcessingClaim(String eventId, String attemptId) {
}
