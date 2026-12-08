package com.localhub.activity.mapper.model;

import java.time.LocalDateTime;

/**
 *  当前活动展示资料的版本，以及仍可公开展示的场次
 */
public record PublicActivityLiveRow(
        String detailVersion,
        Long sessionId,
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
}
