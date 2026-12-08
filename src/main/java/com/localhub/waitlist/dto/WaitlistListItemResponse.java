package com.localhub.waitlist.dto;

import com.localhub.waitlist.domain.WaitlistStatus;
import java.time.LocalDateTime;

/**
 * 我的候补列表项，活动和场馆信息展示关联表中的当前值
 *
 * @param id 候补ID，用于主动取消
 * @param sessionId 场次ID
 * @param activityId 活动ID
 * @param activityTitle 活动标题
 * @param venueName 场馆名称
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param status 候补状态
 * @param joinedAt 加入队列时间
 * @param processedAt 处理完成时间，正在候补时为空
 * @param reservationOrderId 候补成功后的预约订单ID
 * @param failureReason 候补失败原因，非FAILED状态为空
 * @param statusHint 补充展示提示，没有额外提示时为null
 */
public record WaitlistListItemResponse(
        Long id, Long sessionId, Long activityId, String activityTitle,
        String venueName, LocalDateTime startTime, LocalDateTime endTime,
        WaitlistStatus status, LocalDateTime joinedAt, LocalDateTime processedAt,
        Long reservationOrderId, String failureReason,
        String statusHint,
        boolean hotMode
) {
    public WaitlistListItemResponse(
            Long id, Long sessionId, Long activityId, String activityTitle,
            String venueName, LocalDateTime startTime, LocalDateTime endTime,
            WaitlistStatus status, LocalDateTime joinedAt, LocalDateTime processedAt,
            Long reservationOrderId, String failureReason,
            String statusHint
    ) {
        this(id, sessionId, activityId, activityTitle, venueName, startTime, endTime,
                status, joinedAt, processedAt, reservationOrderId, failureReason, statusHint, false);
    }
}
