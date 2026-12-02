package com.localhub.agentaction.dto;

/** 已落账的业务结果，包含执行关联的预约订单或候补记录。 */
public record AgentActionResult(Long reservationOrderId, Long waitlistEntryId) {
}
