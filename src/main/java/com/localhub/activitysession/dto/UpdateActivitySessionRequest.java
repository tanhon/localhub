package com.localhub.activitysession.dto;

import com.localhub.common.text.TextNormalizer;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/**
 * 完整修改活动场次时接收的请求数据
 *
 * @param startTime 场次开始时间
 * @param endTime 场次结束时间
 * @param bookingStartTime 预约开始时间
 * @param bookingEndTime 预约结束时间
 * @param locationDetail 场馆内部位置或集合点，可为空
 * @param capacity 场次总名额
 * @param reason 已发布场次的时间或位置发生实际变化时必填
 */
public record UpdateActivitySessionRequest(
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
        Integer capacity,
        @Size(max = 200, message = "变更原因不能超过200个字符")
        String reason
) {
    public UpdateActivitySessionRequest {
        reason = TextNormalizer.trimToNull(reason);
    }
    /** 兼容既有Java调用，已发布的重要变更必须显式提供原因 */
    public UpdateActivitySessionRequest(
            LocalDateTime startTime,
            LocalDateTime endTime,
            LocalDateTime bookingStartTime,
            LocalDateTime bookingEndTime,
            String locationDetail,
            Integer capacity
    ) {
        this(
                startTime,
                endTime,
                bookingStartTime,
                bookingEndTime,
                locationDetail,
                capacity,
                null
        );
    }
}
