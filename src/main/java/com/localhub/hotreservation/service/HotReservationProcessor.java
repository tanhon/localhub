package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.*;

/** 处理进度、业务结果与通知必须在同一个 MySQL 事务提交。 */
public interface HotReservationProcessor {
    /** 领取当前持久代次的消费者授权编号，适用于无需绑定订阅代次的接管方。 */
    default HotState claim(long sessionId) {
        return claim(sessionId, null);
    }

    /** 在控制行锁内校验代次和可接入资格，再递增消费者授权编号。资格失效时返回 null。 */
    HotState claim(long sessionId, Long expectedGeneration);

    /**
     * 按照 Stream 偏移和消息块时间处理一条命令；消费者授权编号失效时抛出 HotConsumerFencedException。
     * 结果、偏移和预约变更在同一事务提交；系统故障回滚并交给消费回调重试。
     */
    void process(HotCommand command, long offset, long storedAt, long fence);

    /** 能确认原用户申请时持久化失败结果，使维护任务可以按原命令结算预占。 */
    void failCorrupt(HotCommand command, long offset, long fence);

    /** 无可关联申请时只推进偏移。已处理的位置返回 false，消费者授权编号失效时抛出异常。 */
    boolean skipCorrupt(long sessionId, long offset, long fence);
}
