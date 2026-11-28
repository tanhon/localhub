package com.localhub.outbox.domain;

/**
 * 事件发布尝试所需的数据，不是数据库实体
 *
 * @param eventId 事件ID，重发时不变
 * @param eventType 后续用于选择发送器的事件类型
 * @param attemptId 本次领取标识，登记结果时必须带回
 * @param payloadJson 事件正文，供事务外的发送流程使用
 */
public record OutboxPublicationClaim(
		String eventId,
		OutboxEventType eventType,
		String attemptId,
		String payloadJson
) {
}