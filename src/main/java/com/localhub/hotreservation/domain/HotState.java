package com.localhub.hotreservation.domain;

/** 数据库中的模式、消费代次与进度，是重启和恢复的依据。 */
public record HotState(
        long sessionId,
        HotSessionPhase phase,
        long generation,
        long consumerFence,
        long processedOffset,
        String barrierId,
        long barrierAfter) {
}
