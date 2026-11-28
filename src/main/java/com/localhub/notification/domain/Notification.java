package com.localhub.notification.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 站内通知数据库实体，每条通知属于一个接收用户
 */
@Getter
@Setter
@TableName("notification")
public class Notification {
    /** 业务发生时间，按UTC保存，区别于通知实际生成时间 */
    private LocalDateTime occurredAt;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;
    private String type;
    private String title;
    private String content;

    // 关联的业务类型和业务数据ID
    private String bizType;
    private Long bizId;

    // 同一次业务事件使用相同标识，由唯一索引防止重复记录
    private String dedupKey;

    // 0未读，1已读
    private Integer isRead;
    private LocalDateTime readAt;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
