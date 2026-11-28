package com.localhub.outbox.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 保存异步事件及其业务处理、RabbitMQ发布两套独立进度 */
@Getter
@Setter
@NoArgsConstructor
@TableName("outbox_event")
public class OutboxEvent {

    @TableId(type = IdType.INPUT)
    private String id;
    private OutboxEventType eventType;
    private String dedupKey;
    private String payload;
    private OutboxEventStatus status;
    private Integer retryCount;
    private LocalDateTime nextRetryAt;
    private String lastError;
    private String processingAttemptId;
    private LocalDateTime processingLeaseUntil;
    private LocalDateTime processedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private OutboxPublishStatus publishStatus;
    private String publishAttemptId;
    private LocalDateTime publishLeaseUntil;
    private LocalDateTime nextPublishAt;
    private Long publishAttemptCount;
    private String publishLastError;

}
