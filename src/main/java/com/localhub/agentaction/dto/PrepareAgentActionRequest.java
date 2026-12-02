package com.localhub.agentaction.dto;

import com.localhub.agentaction.domain.AgentActionType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** 提交需要用户确认的操作，准备请求 ID 在同一用户内用于幂等重放。 */
public record PrepareAgentActionRequest(
        @NotBlank @Size(max = 64) @Pattern(regexp = "^[A-Za-z0-9._:-]+$") String prepareRequestId,
        @NotNull AgentActionType actionType,
        @NotNull @Positive Long sessionId,
        @Positive Long targetId
) {
}
