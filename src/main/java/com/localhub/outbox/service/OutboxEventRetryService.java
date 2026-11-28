package com.localhub.outbox.service;

import com.localhub.outbox.dto.RetryOutboxEventRequest;

import java.util.UUID;

/**
 * 人工重试入口，调用方必须已经通过管理员权限检查
 */
public interface OutboxEventRetryService {

    /**
     * 登记一次人工重试，不直接处理事件
     *
     * @param operatorId 已验证JWT中的管理员ID
     * @param eventId 要恢复的事件ID
     * @param request 请求标识和操作理由
     */
    void retryDeadEvent(
            Long operatorId,
            UUID eventId,
            RetryOutboxEventRequest request
    );

    /**
     * 恢复已停止的发布任务，交由发布 Job 重新领取
     *
     * @param operatorId 已验证 JWT 中的管理员 ID
     * @param eventId 原事件 ID，重发时保持不变
     * @param request 请求标识和操作理由
     */
    void retryDeadPublication(
            Long operatorId,
            UUID eventId,
            RetryOutboxEventRequest request
    );

}
