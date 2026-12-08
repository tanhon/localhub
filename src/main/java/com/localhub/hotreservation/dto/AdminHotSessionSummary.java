package com.localhub.hotreservation.dto;

import com.localhub.hotreservation.domain.HotSessionPhase;

import java.time.LocalDateTime;

/**
 * 管理端热点场次聚合摘要，避免前端按场次逐个拉取产生 N+1 请求
 */
public record AdminHotSessionSummary(
        long sessionId,
        Long activityId,
        String activityTitle,
        LocalDateTime startTime,
        LocalDateTime endTime,
        Integer capacity,
        Integer remainingCapacity,
        String sessionStatus,
        HotSessionPhase phase,
        long generation,
        long consumerFence,
        long processedOffset,
        String barrierId,
        long barrierAfter
) {
}
