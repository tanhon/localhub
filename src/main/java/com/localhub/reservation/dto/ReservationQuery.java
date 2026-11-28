package com.localhub.reservation.dto;

import com.localhub.reservation.domain.ReservationStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

/**
 * 我的预约筛选条件，用户身份由服务端单独传入
 *
 * @param status 订单状态，不传时查询全部状态
 * @param pageNum 页码，默认1
 * @param pageSize 每页数量，默认10，最多100
 */
public record ReservationQuery(
        ReservationStatus status,
        @Positive(message = "页码必须大于0") Integer pageNum,
        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100") Integer pageSize
) {
    /** 为未传入的页码和每页数量设置默认值 */
    public ReservationQuery {
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 10 : pageSize;
    }

    /**
     * 计算数据库LIMIT使用的偏移量
     *
     * <p>先转为long再相乘，避免大页码计算时发生int溢出
     *
     * @return 从零开始的偏移量
     */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }
}
