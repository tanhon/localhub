package com.localhub.activitysession.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 活动场次数据库实体
 */
@Getter
@Setter
@TableName("activity_session")
public class ActivitySession {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long activityId;

    private LocalDateTime startTime;

    private LocalDateTime endTime;

    private LocalDateTime bookingStartTime;

    private LocalDateTime bookingEndTime;

    private String locationDetail;

    private Integer capacity;

    private Integer remainingCapacity;

    private ActivitySessionStatus status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
