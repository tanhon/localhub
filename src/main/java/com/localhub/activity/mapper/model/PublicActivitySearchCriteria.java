package com.localhub.activity.mapper.model;

import com.localhub.activity.dto.PublicActivitySort;

import java.time.LocalDateTime;

/**
 * 普通用户活动查询在数据访问层使用的条件
 *
 * @param keyword 规范化后的活动关键字
 * @param categoryId 分类ID
 * @param city 规范化后的城市
 * @param district 规范化后的区县
 * @param beginTime 场次开始时间下限
 * @param endTimeExclusive 场次开始时间上限，不包含该时间点
 * @param pageNum 页码
 * @param pageSize 每页数量
 * @param hotOnly 是否仅筛选包含活跃热点场次的活动
 * @param sort 列表排序方式
 */
public record PublicActivitySearchCriteria(
        String keyword,
        Long categoryId,
        String city,
        String district,
        LocalDateTime beginTime,
        LocalDateTime endTimeExclusive,
        int pageNum,
        int pageSize,
        boolean hotOnly,
        PublicActivitySort sort
) {

    public PublicActivitySearchCriteria {
        sort = sort == null ? PublicActivitySort.HOT_FIRST : sort;
    }

    public PublicActivitySearchCriteria(
            String keyword,
            Long categoryId,
            String city,
            String district,
            LocalDateTime beginTime,
            LocalDateTime endTimeExclusive,
            int pageNum,
            int pageSize
    ) {
        this(keyword, categoryId, city, district, beginTime, endTimeExclusive, pageNum, pageSize, false, PublicActivitySort.HOT_FIRST);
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
