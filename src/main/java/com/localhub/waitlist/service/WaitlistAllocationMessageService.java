package com.localhub.waitlist.service;

import java.util.UUID;

/**
 * 处理候补名额释放消息的业务入口
 */
public interface WaitlistAllocationMessageService {

	/**
	 * 检查场次是否可分配，同一事件重复送达时不再次分配
	 *
	 * @param eventId   原 Outbox 事件 ID，重投时保持不变
	 * @param sessionId 消息中声明的活动场次 ID
	 */
	void handle(
			UUID eventId,
			Long sessionId
	);


}
