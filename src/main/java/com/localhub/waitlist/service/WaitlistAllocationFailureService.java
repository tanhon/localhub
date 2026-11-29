package com.localhub.waitlist.service;

import com.localhub.common.response.PageResponse;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import org.springframework.amqp.core.Message;

import java.util.UUID;

/** 候补分配失败原因的记录、死信归档、查询和人工复核入口。 */
public interface WaitlistAllocationFailureService {

    /**
     * 在业务回滚后独立保存最近一次应用侧失败原因
     *
     * @param message 主队列投递的原始消息
     * @param eventId 已解析的事件 ID，尚未解析时可为空
     * @param code 应用侧失败分类
     * @param failure 原异常，只保存其类型
     */
    void recordCause(
            Message message,
            UUID eventId,
            WaitlistAllocationFailureCode code,
            RuntimeException failure
    );

    /**
     * 登记首次死信归档时间，保留已经捕获的应用失败原因
     * <p>空指针保护：首次消费失败时x-death为null</p>
     *
     * @param message 死信队列投递的消息
     */
    void archive(Message message);

    /**
     * 分页查询已归档的死信，排除仍在重试的临时失败
     *
     * @param query 分页条件和可选的事件 ID
     * @return 按首次归档时间倒序排列的失败记录
     */
    PageResponse<AdminWaitlistFailureResponse> listArchived(AdminWaitlistFailureQuery query);

    /** 复核已归档的消费死信，审计与候补处理在同一事务提交。 */
    void recoverDeadLetteredEvent(Long operatorId, UUID eventId, RetryOutboxEventRequest request);
}
