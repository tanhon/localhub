package com.localhub.activitysession.dto;

import java.time.LocalDateTime;

/**
 * 普通用户查看的活动场次
 *
 * @param id 场次ID
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param bookingStartTime 预约开始时间
 * @param bookingEndTime 预约结束时间
 * @param locationDetail 场馆内部位置或集合点
 * @param capacity 场次总名额
 * @param remainingCapacity 当前剩余名额
 */
public record PublicActivitySessionResponse(
        Long id,
        LocalDateTime startTime,
        LocalDateTime endTime,
        LocalDateTime bookingStartTime,
        LocalDateTime bookingEndTime,
        String locationDetail,
        Integer capacity,
        Integer remainingCapacity,
        boolean hotMode,
        boolean hotPaused
) {
    public PublicActivitySessionResponse(
            Long id,
            LocalDateTime startTime,
            LocalDateTime endTime,
            LocalDateTime bookingStartTime,
            LocalDateTime bookingEndTime,
            String locationDetail,
            Integer capacity,
            Integer remainingCapacity
    ) {
        this(id, startTime, endTime, bookingStartTime, bookingEndTime, locationDetail, capacity, remainingCapacity, false, false);
    }
}
