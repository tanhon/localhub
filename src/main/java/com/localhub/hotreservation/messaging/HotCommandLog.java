package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.domain.HotCommand;

import java.util.Set;

/** 持久申请日志，确认只代表消息保存，不代表预约成功。 */
public interface HotCommandLog {
    void ensure(long sessionId, long generation);

    Set<Long> attachedSessionIds();

    boolean needsReattach(long sessionId, long generation);

    /** 摘下当前注册，返回可在数据库锁外关闭的这一组客户端。 */
    Runnable detach(long sessionId);

    boolean publish(HotCommand command);

    HotStreamDiagnostics diagnostics(long sessionId);

    void delete(long sessionId);
}
