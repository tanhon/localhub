package com.localhub.outbox.domain;

/** 管理员对 Outbox 事件执行的人工操作类型。 */
public enum OutboxEventRetryAction {
    EVENT_RETRY,
    PUBLICATION_RETRY,
    DEAD_LETTER_RECOVERY
}
