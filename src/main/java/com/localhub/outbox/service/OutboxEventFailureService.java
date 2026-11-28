package com.localhub.outbox.service;

import com.localhub.outbox.domain.OutboxProcessingClaim;

/** 在事件处理事务回滚后，独立记录本次尝试的失败结果。 */
public interface OutboxEventFailureService {

    /** 成功记录时返回 true，领取已失效或已记录时返回 false。 */
    boolean recordFailure(OutboxProcessingClaim claim, RuntimeException failure);
}
