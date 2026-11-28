package com.localhub.notification.service;


import com.localhub.activitychange.domain.ActivityChange;
import com.localhub.common.response.PageResponse;
import com.localhub.notification.dto.NotificationListItemResponse;
import com.localhub.notification.dto.NotificationQuery;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 站内通知业务接口
 *
 */
public interface NotificationService {
    /** 按订单号幂等生成正式预约成功通知。 */
    void createReservationConfirmed(Long userId, Long orderId, String activityTitle, LocalDateTime occurredAt);
    /** 使用原始事件的UTC业务时间生成候补成功通知，不因重试刷新历史时间 */
    void createWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle,
            LocalDateTime occurredAt
    );

    /** 根据变更发生时的安排生成历史通知，不在消费时重新筛选参与者 */
    void createActivityChanged(
            Long userId,
            ActivityChange change,
            String activityTitle,
            List<String> fields,
            LocalDateTime previousSessionStart
    );

    /**
     * 为成功转正的用户生成通知
     *
     * @param userId        接受通知的用户ID
     * @param waitlistId    成功转正的候补记录ID
     * @param orderId       本次生成的预约订单ID
     * @param activityTitle 活动标题，用于组织通知的正文
     */
    void createWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle
    );


    /**
     *  分页查询当前用户的通知，不改变通知的已读状态
     *
     * @param userId 当前用户ID
     * @param query 已读状态与分页条件
     * @return 当前用户的通知分页结果
     */
    PageResponse<NotificationListItemResponse> listNotifications(
            Long userId,
            NotificationQuery query
    );

    /**
     *  查询当前用户未读通知的数量
     *
     * @param userId 当前用户ID
     * @return 未读通知数量
     */
    long countUnread(Long userId);

    /**
     *  将当前用户的未读通知标记为已读，重复标记不覆盖首次标记的时间
     *
     * @param userId 当前用户ID
     * @param notificationId 通知ID
     */
    void markRead(
            Long userId,
            Long notificationId
    );

}
