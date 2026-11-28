package com.localhub.activitysession.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/**
 * 创建活动场次时接收的请求数据
 *
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param bookingStartTime 预约开始时间
 * @param bookingEndTime 预约结束时间
 * @param locationDetail 场馆内部位置或集合点，可为空
 * @param capacity 场次总名额
 */
public record CreateActivitySessionRequest(
        @NotNull(message = "场次开始时间不能为空")
        LocalDateTime startTime,

        @NotNull(message = "场次结束时间不能为空")
        LocalDateTime endTime,

        @NotNull(message = "预约开始时间不能为空")
        LocalDateTime bookingStartTime,

        @NotNull(message = "预约结束时间不能为空")
        LocalDateTime bookingEndTime,

        @Size(max = 255, message = "场次位置说明不能超过255个字符")
        String locationDetail,

        @NotNull(message = "场次总名额不能为空")
        @Positive(message = "场次总名额必须大于0")
        Integer capacity
) {
}
