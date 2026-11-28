package com.localhub.waitlist.dto;

import com.localhub.waitlist.domain.WaitlistStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

/**
 * 我的候补分页条件，用户身份由服务端单独传入
 *
 * @param status 候补状态，不传时查询全部状态
 * @param pageNum 页码，默认1
 * @param pageSize 每页数量，默认10且最多100
 */
public record WaitlistQuery(
        WaitlistStatus status,
        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize
) {
    /** 未传入分页参数时设置默认值 */
    public WaitlistQuery {
        pageNum = pageNum == null ? 1 : pageNum;
        pageSize = pageSize == null ? 10 : pageSize;
    }

    /**
     * 计算LIMIT使用的偏移量，先转long避免大页码乘法溢出
     *
     * @return 从零开始的查询偏移量
     */
    public long offset() {
        return ((long) pageNum - 1) * pageSize;
    }
}
