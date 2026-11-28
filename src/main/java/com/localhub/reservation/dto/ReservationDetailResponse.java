package com.localhub.reservation.dto;

import com.localhub.reservation.domain.ReservationStatus;

import java.time.LocalDateTime;

/**
 * 用户的预约详情，活动、场馆和场次信息展示当前关联数据
 */
public record ReservationDetailResponse(
        Long id,
        Long sessionId,
        Long activityId,
        String activityTitle,
        String venueName,
        String city,
        String district,
        String address,
        String locationDetail,
        LocalDateTime startTime,
        LocalDateTime endTime,
        ReservationStatus status,
        LocalDateTime reservedAt,
        LocalDateTime cancelledAt
) {
}