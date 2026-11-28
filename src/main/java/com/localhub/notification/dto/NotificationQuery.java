package com.localhub.notification.dto;


import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;

/**
 * 当前用户的通知分页条件，不接收用户身份参数
 *
 * @param isRead   已读状态，0未读、1已读，不传则查询全部
 * @param pageNum  页码，默认1
 * @param pageSize 每页数量，默认10且最多100
 */
public record NotificationQuery(
        @Min(value = 0, message = "已读状态只能是0或者1")
        @Max(value = 1, message = "已读状态只能是0或者1")
        Integer isRead,

        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize
) {

    /**
     * 未传入分页参数时使用默认值
     */
    public NotificationQuery {
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 10 : pageSize;
    }


    /**
     *  计算当前页的起始偏移量
     *
     * @return 从零开始的查询偏移量
     */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }


}
