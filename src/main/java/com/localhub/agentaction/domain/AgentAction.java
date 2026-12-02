package com.localhub.agentaction.domain;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 操作账本数据库行，时间字段统一存储 UTC 毫秒值。 */
@Getter
@Setter
public class AgentAction {
    private String id;
    private Long userId;
    private String prepareRequestId;
    private AgentActionType actionType;
    private Long sessionId;
    private Long targetId;
    private AgentActionStatus status;
    private String summaryJson;
    private String resultJson;
    private String errorCode;
    private String errorMessage;
    private String hotRequestId;
    private LocalDateTime expiresAt;
    private LocalDateTime confirmedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
