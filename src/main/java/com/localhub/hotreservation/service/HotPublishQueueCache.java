package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotCommand;

/** 管理待发布队列的确认、补发独占期、延后重试与队列统计。 */
public interface HotPublishQueueCache {
    /** 持久日志确认后记录确认并移出待发队列，结算前继续保留未结算的名额预占。 */
    void markAccepted(HotCommand command);

    /** 首次发布确认不明时提前下一次补发时间；已被领取或移出的申请保持现有状态。 */
    void deferInitialPublish(HotCommand command);

    /** 原子领取一笔到期待发申请，递增尝试次数并刷新发送独占期（防止多实例并发重发）。无可领取项时返回 null。 */
    PublishRetry claimDuePublish(long sessionId, long generation);

    /** 补发失败后由当前代次的最新领取者延后下次重试时间；已移出的申请保持现有状态。 */
    void deferFailedPublish(PublishRetry retry);

    /** 返回当前代待发数量。队列缺失返回 null，队列完整且已清空返回 0。 */
    Long pendingPublishCount(long sessionId, long generation);

    /** 返回待发总数、到期可补发数量及最早一条可辨识申请。队列缺失时返回 null。 */
    PublishQueueStats pendingPublishStats(long sessionId, long generation);

    /** 补发时复用原命令，尝试次数用于拒绝过期的延后重试写入。 */
    record PublishRetry(HotCommand command, long attempt) {}

    /** 待发总数包含处于发送独占期和等待重试中的申请，到期数只统计可立即领取的申请。明细无法确认时保留空值。 */
    record PublishQueueStats(long pendingCount, Long oldestPendingAgeMs, String oldestRequestId,
                             Long oldestRetryAttemptCount, Long dueRetryCount) {}
}
