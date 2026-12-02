package com.localhub.agentaction.dto;

import java.time.Instant;

/** 准备时写入账本、随操作返回的确认卡片快照。 */
public record AgentActionCard(
        Long activityId,
        String activityTitle,
        String venueName,
        Instant startsAt,
        Instant endsAt,
        Integer remainingCapacitySnapshot,
        String summary
) {
}
