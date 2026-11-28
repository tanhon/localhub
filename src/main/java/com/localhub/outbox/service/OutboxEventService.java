package com.localhub.outbox.service;


import com.localhub.common.response.PageResponse;
import com.localhub.outbox.dto.AdminOutboxEventDetailResponse;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxEventResponse;
import com.localhub.outbox.dto.AdminOutboxPublicationQuery;
import com.localhub.outbox.dto.AdminOutboxPublicationResponse;

import java.util.UUID;

/**
 * 记录业务事件并提供事件排查查询
 */
public interface OutboxEventService {
    /** 在预约事务内保存成功通知，异步生成站内消息。 */
    void recordReservationConfirmed(Long userId, Long orderId, String activityTitle);


    /**
     *  记录候补成功事件，必须在已有的业务事务中调用
     *
     * @param userId 接受通知的用户ID
     * @param waitlistId 候补记录ID
     * @param orderId 转正生成的预约订单ID
     * @param activityTitle 事件发生时的活动名称
     */
    void recordWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle
    );

    /**
     * 分页查询管理端事件排查信息，不修改事件状态
     *
     * @param query 状态与分页条件
     * @return 事件分页结果，不包含原始payload
     */
    PageResponse<AdminOutboxEventResponse> listEventsForAdmin(
            AdminOutboxEventQuery query
    );

    /** 按发布状态查询候补分配事件，不修改任何状态 */
    PageResponse<AdminOutboxPublicationResponse> listPublicationsForAdmin(
            AdminOutboxPublicationQuery query
    );

    /** 按事件 ID 查看排查信息。 */
    AdminOutboxEventDetailResponse getEventForAdmin(UUID eventId);

    /**
     *  在取消事务内登记某次预约释放名额产生的信号
     *
     * @param reservationId 预约ID
     * @param sessionId 对应的场次ID
     */
    void recordWaitlistCapacityAvailable(
            Long reservationId,
            Long sessionId
    );

}
