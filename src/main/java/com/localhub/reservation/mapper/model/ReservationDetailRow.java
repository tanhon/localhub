package com.localhub.reservation.mapper.model;

import com.localhub.reservation.domain.ReservationStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 预约详情的数据库关联查询结果
 */
@Getter
@Setter
public class ReservationDetailRow {

    private Long id;
    private Long sessionId;
    private Long activityId;
    private String activityTitle;
    private String venueName;
    private String city;
    private String district;
    private String address;
    private String locationDetail;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private ReservationStatus status;
    private LocalDateTime reservedAt;
    private LocalDateTime cancelledAt;

}