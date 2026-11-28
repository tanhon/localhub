package com.localhub.reservation.dto;

import com.localhub.reservation.domain.ReservationStatus;

import java.time.LocalDateTime;

/**
 * 预约操作的响应数据
 *
 * @param id 预约订单ID
 * @param sessionId 预约场次ID
 * @param status 预约状态
 * @param reservedAt 预约成功时间
 * @param cancelledAt 取消时间，未取消时为空
 */
public record ReservationResponse(
        Long id,
        Long sessionId,
        ReservationStatus status,
        LocalDateTime reservedAt,
        LocalDateTime cancelledAt
) {
}
