package com.localhub.waitlist.dto;

import com.localhub.waitlist.domain.WaitlistStatus;
import java.time.LocalDateTime;

/**
 * 候补结果，WAITING代表申请已登记，不代表已经预约成功
 *
 * @param id 候补记录ID
 * @param sessionId 场次ID
 * @param status 候补状态
 * @param joinedAt 加入队列的时间
 * @param reservationOrderId 成功转正后生成的订单ID，正在候补时为空
 * @param processedAt 处理完成时间，正在候补时为空
 */
public record WaitlistResponse(
        Long id, Long sessionId, WaitlistStatus status, LocalDateTime joinedAt,
        Long reservationOrderId, LocalDateTime processedAt
) {}
