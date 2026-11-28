package com.localhub.outbox.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 *  一次成功登记的人工重试操作，同时作为重复请求的识别依据
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("outbox_event_retry_log")
public class OutboxEventRetryLog {

    // 使用请求携带的UUID，识别出重复请求
    @TableId(type = IdType.INPUT)
    private String id;

    private String eventId;
    private Long operatorId;
    private String reason;
    private Integer previousRetryCount;
    private String previousError;
    private LocalDateTime createdAt;

}
