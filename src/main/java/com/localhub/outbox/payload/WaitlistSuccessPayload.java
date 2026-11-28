package com.localhub.outbox.payload;


/**
 *  生成候补成功通知所需的事件内容
 *
 * @param userId 接受通知的用户ID
 * @param waitlistId 已成功转正的候补记录ID
 * @param orderId 转正生成的预约订单ID
 * @param activityTitle 事件发生时的活动名称
 */
public record WaitlistSuccessPayload(
        Long userId,
        Long waitlistId,
        Long orderId,
        String activityTitle
) {
}
