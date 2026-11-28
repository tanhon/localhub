package com.localhub.waitlist.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

import java.util.UUID;

/** 按可选事件 ID 查询已归档死信 */
public record AdminWaitlistFailureQuery(
        UUID eventId,
        @Positive Integer pageNum,
        @Positive @Max(100) Integer pageSize
) {
    public AdminWaitlistFailureQuery {
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 20 : pageSize;
    }

    /** 返回从零开始的分页偏移量 */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }
}
