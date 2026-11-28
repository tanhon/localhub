package com.localhub.activitychange.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 已提交的重要变更记录，业务中只新增和读取，不修改历史内容
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("activity_change")
public class ActivityChange {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long activityId;
    private Long sessionId;
    private Long operatorId;
    private String reason;
    private String changedFields;
    private String beforeData;
    private String afterData;
    /** 业务发生时间，按UTC保存，不能在重试时改成当前时间 */
    private LocalDateTime occurredAt;
}
