package com.localhub.messaging.message;

/**
 * 提示某个场次可能存在需要分配的空余名额
 *
 * @param eventId 稳定的业务事件ID
 * @param sessionId 需要重新检查名额的场次ID
 */
public record WaitlistAllocationMessage (
		String eventId,
		Long sessionId
){
}
