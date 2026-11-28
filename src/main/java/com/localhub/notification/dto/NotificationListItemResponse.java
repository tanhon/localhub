package com.localhub.notification.dto;

import java.time.LocalDateTime;

/**
 * 通知列表展示数据，不包含接收人ID和内部防重复标识
 *
 * @param id 通知ID
 * @param type 通知类型
 * @param title 通知标题
 * @param content 通知正文
 * @param bizType 关联业务类型
 * @param bizId 关联业务ID
 * @param isRead 已读状态，0未读、1已读
 * @param readAt 标记已读的时间，未读时为空
 * @param createdAt 通知创建时间
 * @param occurredAt 业务发生时间，已从数据库UTC转换为Asia/Shanghai，展示和排序依据该时间
 */
public record NotificationListItemResponse(
        Long id,
        String type,
        String title,
        String content,
        String bizType,
        Long bizId,
        Integer isRead,
        LocalDateTime readAt,
        LocalDateTime createdAt,
        LocalDateTime occurredAt
) {
    /** 兼容原有Java调用，新接口始终应提供真实业务时间 */
    public NotificationListItemResponse(
            Long id,
            String type,
            String title,
            String content,
            String bizType,
            Long bizId,
            Integer isRead,
            LocalDateTime readAt,
            LocalDateTime createdAt
    ) {
        this(
                id,
                type,
                title,
                content,
                bizType,
                bizId,
                isRead,
                readAt,
                createdAt,
                createdAt
        );
    }
}
