package com.localhub.activitysession.dto;

import com.localhub.activitysession.domain.ActivitySessionStatus;

import java.time.LocalDateTime;

/**
 * 返回给活动管理端的场次数据
 *
 * @param id 场次ID
 * @param activityId 活动ID
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param bookingStartTime 预约开始时间
 * @param bookingEndTime 预约结束时间
 * @param locationDetail 场馆内部位置或集合点
 * @param capacity 场次总名额
 * @param remainingCapacity 当前剩余名额
 * @param status 场次状态
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record AdminActivitySessionResponse(
        Long id,
        Long activityId,
        LocalDateTime startTime,
        LocalDateTime endTime,
        LocalDateTime bookingStartTime,
        LocalDateTime bookingEndTime,
        String locationDetail,
        Integer capacity,
        Integer remainingCapacity,
        ActivitySessionStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
