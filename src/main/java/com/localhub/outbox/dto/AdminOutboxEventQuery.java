package com.localhub.outbox.dto;

import com.localhub.outbox.domain.OutboxEventStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

public record AdminOutboxEventQuery(

        OutboxEventStatus status,

        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize
) {

    public AdminOutboxEventQuery {
        status = status == null ? OutboxEventStatus.DEAD : status;
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 20 : pageSize;

    }

    /**
     *
     * @return 从零开始的查询偏移量
     */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }

}
