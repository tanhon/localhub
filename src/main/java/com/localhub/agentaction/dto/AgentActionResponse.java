package com.localhub.agentaction.dto;

import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.domain.AgentActionType;

import java.time.Instant;

/** 对当前用户返回的操作快照。 */
public record AgentActionResponse(
        String actionId,
        AgentActionType actionType,
        Long sessionId,
        Long targetId,
        AgentActionStatus status,
        Instant expiresAt,
        Instant confirmedAt,
        Instant createdAt,
        AgentActionCard card,
        AgentActionResult result,
        AgentActionError error
) {
}
