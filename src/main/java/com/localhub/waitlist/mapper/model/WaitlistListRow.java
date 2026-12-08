package com.localhub.waitlist.mapper.model;

import com.localhub.waitlist.domain.WaitlistStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 候补关联查询结果，与WaitlistEntryMapper.xml中的resultMap字段对应 */
@Getter
@Setter
public class WaitlistListRow {
    private Long id;
    private Long sessionId;
    private Long activityId;
    private String activityTitle;
    private String venueName;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private LocalDateTime bookingEndTime;
    private WaitlistStatus status;
    private LocalDateTime joinedAt;
    private LocalDateTime processedAt;
    private Long reservationOrderId;
    private String failureReason;
    private boolean hotMode;
}
