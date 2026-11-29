package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.domain.HotCommand;

import java.util.Set;

/** 持久日志负责保存与按序交付申请，消费事务另行确定预约结果。 */
public interface HotCommandLog {
    /** 在复查场次可接入资格后，确保该场次已创建日志及本机客户端，消费订阅绑定给定代次。 */
    void ensure(long sessionId, long generation);

    /** 返回本机仍持有生产者或消费者的场次集合，供维护任务断开已失效的旧连接。 */
    Set<Long> attachedSessionIds();

    /** 本机订阅代次过期或接管失败时返回 true，供维护任务重新接入。 */
    boolean needsReattach(long sessionId, long generation);

    /** 在锁内注销当前注册并使旧订阅失效；返回锁外关闭该组客户端的回调，未接入时返回 null。 */
    Runnable detach(long sessionId);

    /** 向本机生产者发送命令并等待确认。生产者缺失、确认超时或失败均返回 false。 */
    boolean publish(HotCommand command);

    /** 读取已有连接上的 Broker 统计和本机消费快照。断开时返回相应状态和未知字段。 */
    HotStreamDiagnostics diagnostics(long sessionId);

    /** 关闭本机客户端并删除已排空场次的日志。在退役事务之外调用，允许重复删除。 */
    void delete(long sessionId);
}
