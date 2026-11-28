package com.localhub.outbox.service;

import com.localhub.outbox.domain.OutboxProcessingClaim;

/** 领取并处理已提交的本地通知事件。 */
public interface OutboxEventProcessingService {

    /** 独立提交本次领取，事件当前不可领取时返回 null。 */
    OutboxProcessingClaim claim(String eventId);

    /** 在事务内处理已领取的事件，领取已不可用或替换时返回 false。 */
    boolean processOne(OutboxProcessingClaim claim);
}
