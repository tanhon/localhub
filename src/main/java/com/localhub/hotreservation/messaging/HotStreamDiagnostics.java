package com.localhub.hotreservation.messaging;

import java.time.Instant;

/** Broker 日志位置与当前应用实例观测到的消费进度。 */
public record HotStreamDiagnostics(
        String streamName,
        String statsStatus,
        Long firstOffset,
        Long committedOffset,
        Long committedChunkId,
        boolean localConsumerActive,
        Long localConsumerFence,
        Long lastLocalProcessedOffset,
        Instant lastLocalProcessedAt,
        Head localHead) {

    /** 当前处理的消息。尝试次数包含正在执行的一次，最近错误为异常类型。 */
    public record Head(
            String requestId,
            long offset,
            Instant storedAt,
            int attempts,
            Instant firstFailedAt,
            Instant lastFailedAt,
            String lastError) {}
}
