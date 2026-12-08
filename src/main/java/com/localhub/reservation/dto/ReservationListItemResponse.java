package com.localhub.reservation.dto;

import com.localhub.reservation.domain.ReservationStatus;
import java.time.LocalDateTime;

/**
 * 我的预约列表项，名称和时间展示当前关联数据，暂不保存下单时的快照
 *
 * @param id 订单ID，取消预约时使用
 * @param sessionId 场次ID
 * @param activityId 活动ID
 * @param activityTitle 活动标题
 * @param venueName 场馆名称
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param status 预约状态
 * @param reservedAt 预约时间
 * @param cancelledAt 取消时间，未取消时为空
 */
public record ReservationListItemResponse(
        Long id, Long sessionId, Long activityId, String activityTitle,
        String venueName, LocalDateTime startTime, LocalDateTime endTime,
        ReservationStatus status, LocalDateTime reservedAt, LocalDateTime cancelledAt,
        boolean hotMode
) {
    public ReservationListItemResponse(
            Long id, Long sessionId, Long activityId, String activityTitle,
            String venueName, LocalDateTime startTime, LocalDateTime endTime,
            ReservationStatus status, LocalDateTime reservedAt, LocalDateTime cancelledAt
    ) {
        this(id, sessionId, activityId, activityTitle, venueName, startTime, endTime, status, reservedAt, cancelledAt, false);
    }
}
