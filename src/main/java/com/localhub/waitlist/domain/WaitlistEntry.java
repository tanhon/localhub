package com.localhub.waitlist.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 候补数据库实体，一条记录表示一个用户对一个场次的等待申请 */
@Getter
@Setter
@TableName("waitlist_entry")
public class WaitlistEntry {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long sessionId;
    private Long reservationOrderId;
    private WaitlistStatus status;
    private LocalDateTime joinedAt;
    private LocalDateTime processedAt;
    private String failureReason;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    // active_marker由数据库自动生成，不作为插入或更新字段
}
