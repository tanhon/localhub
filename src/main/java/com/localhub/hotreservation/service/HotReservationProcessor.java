package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.*;

/** 处理进度、业务结果与通知必须在同一个 MySQL 事务提交。 */
public interface HotReservationProcessor {
    default HotState claim(long sessionId) {
        return claim(sessionId, null);
    }

    HotState claim(long sessionId, Long expectedGeneration);

    void process(HotCommand command, long offset, long storedAt, long fence);

    void failCorrupt(HotCommand command, long offset, long fence);

    boolean skipCorrupt(long sessionId, long offset, long fence);
}
