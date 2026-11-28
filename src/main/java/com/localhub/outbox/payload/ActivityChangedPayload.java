package com.localhub.outbox.payload;

/**
 * 已固定接收人的活动变更通知任务，重试时不重新筛选参与者
 *
 * @param changeId 不可变的变更记录ID
 * @param userId 变更发生时确定的接收人
 */
public record ActivityChangedPayload(
        Long changeId,
        Long userId
) {
}
