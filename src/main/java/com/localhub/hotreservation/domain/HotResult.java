package com.localhub.hotreservation.domain;

/**
 * 业务终态及同一事务取得的容量快照，同时作为 Redis 待同步记录。
 */
public record HotResult(
        long sessionId,
        String requestId,
        long userId,
        String commandType,
        Long targetId,
        long generation,
        long streamOffset,
        String status,
        String reason,
        Long businessId,
        int remainingCapacity,
        long waitingCount) {
}
