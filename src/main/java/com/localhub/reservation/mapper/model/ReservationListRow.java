package com.localhub.reservation.mapper.model;

import com.localhub.reservation.domain.ReservationStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 当前用户预约列表的数据库关联查询结果
 *
 * <p>字段与ReservationOrderMapper.xml中的resultMap对应
 * 仅在数据访问层与业务层之间传递，不直接作为接口响应
 */
@Getter
@Setter
public class ReservationListRow {
    private Long id;
    private Long sessionId;
    private Long activityId;
    private String activityTitle;
    private String venueName;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private ReservationStatus status;
    private LocalDateTime reservedAt;
    private LocalDateTime cancelledAt;
}
