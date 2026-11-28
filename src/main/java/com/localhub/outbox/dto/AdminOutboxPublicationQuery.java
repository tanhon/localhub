package com.localhub.outbox.dto;

import com.localhub.outbox.domain.OutboxPublishStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

/** 管理端发布列表条件，默认查看停止自动发布的事件 */
public record AdminOutboxPublicationQuery(
        OutboxPublishStatus publishStatus,
        @Positive(message = "页码必须大于0") Integer pageNum,
        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100") Integer pageSize
) {
    public AdminOutboxPublicationQuery {
        publishStatus = publishStatus == null ? OutboxPublishStatus.DEAD : publishStatus;
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 20 : pageSize;
    }

    /** 返回从零开始的分页偏移量 */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }
}
