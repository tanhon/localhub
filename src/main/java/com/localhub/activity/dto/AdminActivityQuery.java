package com.localhub.activity.dto;

import com.localhub.activity.domain.ActivityStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 管理端活动分页查询条件
 *
 * @param keyword 活动标题关键字，可为空
 * @param status 活动状态，可为空
 * @param categoryId 分类ID，可为空
 * @param venueId 场馆ID，可为空
 * @param creatorId 创建者ID，可为空
 * @param pageNum 页码，默认值为1
 * @param pageSize 每页数量，默认值为20且最大为100
 */
public record AdminActivityQuery(
        @Size(max = 100, message = "活动标题关键字不能超过100个字符")
        String keyword,

        ActivityStatus status,

        @Positive(message = "分类ID必须大于0")
        Long categoryId,

        @Positive(message = "场馆ID必须大于0")
        Long venueId,

        @Positive(message = "创建者ID必须大于0")
        Long creatorId,

        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize
) {

    private static final int DEFAULT_PAGE_NUM = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;

    /**
     * 为未传入的分页参数设置默认值
     */
    public AdminActivityQuery {
        pageNum = pageNum == null ? DEFAULT_PAGE_NUM : pageNum;
        pageSize = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
    }

    /**
     * 创建只替换标题关键字的新查询条件
     *
     * @param normalizedKeyword 去除首尾空格后的关键字
     * @return 新的查询条件
     */
    public AdminActivityQuery withKeyword(String normalizedKeyword) {
        return new AdminActivityQuery(
                normalizedKeyword,
                status,
                categoryId,
                venueId,
                creatorId,
                pageNum,
                pageSize
        );
    }

    /**
     * 创建只替换创建者ID的新查询条件，用于主办方视角强制锁定本人数据
     *
     * @param scopedCreatorId 强制限定的创建者ID
     * @return 新的查询条件
     */
    public AdminActivityQuery withCreatorId(Long scopedCreatorId) {
        return new AdminActivityQuery(
                keyword,
                status,
                categoryId,
                venueId,
                scopedCreatorId,
                pageNum,
                pageSize
        );
    }

    /**
     * 计算当前页在数据库查询中的偏移量
     *
     * @return 数据库查询偏移量
     */
    public long offset() {
        return (long) (pageNum - 1) * pageSize;
    }
}
