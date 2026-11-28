package com.localhub.outbox.payload;

/**
 * 候补分配信号在Outbox中保存的业务数据
 *
 * @param sessionId 场次ID
 */
public record WaitlistCapacityAvailablePayload(
		Long sessionId
) {
}
