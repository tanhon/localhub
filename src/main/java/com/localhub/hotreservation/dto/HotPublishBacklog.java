package com.localhub.hotreservation.dto;

import com.localhub.hotreservation.messaging.HotStreamDiagnostics;

import java.time.Instant;

/** 热点申请各阶段的管理端诊断。空值表示该项未知或无对应记录。 */
public record HotPublishBacklog(long sessionId, long generation, String phase,
                                Long pendingCount, Long oldestPendingAgeMs,
                                String oldestPendingRequestId, Long oldestPendingRetryAttempts, Long dueRetryCount,
                                StreamBacklog stream, SyncBacklog redisSync, RequestProgress request) {
    public record StreamBacklog(String streamName, String statsStatus, Long firstOffset, Long committedOffset,
                                Long committedChunkId, long processedOffset, Long offsetLag,
                                boolean localConsumerActive, Long lastLocalProcessedOffset,
                                Instant lastLocalProcessedAt, Long oldestObservedAgeMs,
                                HotStreamDiagnostics.Head localHead) {
    }

    public record SyncBacklog(long pendingCount, String oldestRequestId, Long oldestAgeMs) {
    }

    public record RequestProgress(String requestId, String stage, String result, String reason, Long streamOffset,
                                  Long stageAgeMs) {
    }
}
