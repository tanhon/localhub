package com.localhub.agentaction.domain;

/** 操作账本的生命周期状态。 */
public enum AgentActionStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    REJECTED,
    EXPIRED,
    EXECUTING,
    UNKNOWN
}
