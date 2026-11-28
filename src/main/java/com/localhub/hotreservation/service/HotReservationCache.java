package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.dto.HotCommandRequest;

/** Redis 受理额度与临时申请；最终结果由 MySQL 和持久日志决定。 */
public interface HotReservationCache {
    boolean healthy(long sessionId);

    void initialize(
            long sessionId,
            long generation,
            int remaining,
            long waiting,
            long bookingStart,
            long bookingEnd,
            long start,
            long balanceSnapshotOffset);

    Admission admit(long sessionId, long userId, long authVersion, HotCommandRequest request,
                    boolean allowNew, long expectedGeneration);

    record Admission(AdmissionStatus status, HotCommand command) {}

    enum AdmissionStatus { NEW, EXISTING, SETTLED, GENERATION_CHANGED }

    HotCommand command(long sessionId, String requestId);

    boolean accepted(long sessionId, String requestId);

    void markAccepted(HotCommand command);

    void deferInitialPublish(HotCommand command);

    PublishRetry claimDuePublish(long sessionId, long generation);

    void deferFailedPublish(PublishRetry retry);

    Long claimMaintain(long sessionId, long generation);

    record PublishRetry(HotCommand command, long attempt) {}

    /**
     * 返回待发数量，当前代次的队列缺失时为空
     */
    Long pendingPublishCount(long sessionId, long generation);

    /**
     * 返回当前代次的待发诊断，队列缺失时为空
     */
    PublishQueueStats pendingPublishStats(long sessionId, long generation);

    /**
     * 到期数量表示当前可领取发布的申请数。最老申请无法从有限的查询范围确认时，相关字段为空。
     */
    record PublishQueueStats(long pendingCount, Long oldestPendingAgeMs, String oldestRequestId,
                             Long oldestRetryAttemptCount, Long dueRetryCount) {}

    boolean settle(HotResult result);

    void pause(long sessionId);

    void remove(long sessionId);
}
