package com.localhub.activity.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDate;

/**
 * 普通用户查询活动时使用的筛选与分页条件
 *
 * @param keyword 活动标题或简介关键字，可为空
 * @param categoryId 分类ID，可为空
 * @param city 城市，可为空
 * @param district 区县，可为空
 * @param beginDate 场次开始日期下限，可为空
 * @param endDate 场次开始日期上限，可为空
 * @param pageNum 页码，默认值为1
 * @param pageSize 每页数量，默认值为12且最大为100
 */
public record PublicActivityQuery(
        @Size(max = 100, message = "活动关键字不能超过100个字符")
        String keyword,

        @Positive(message = "分类ID必须大于0")
        Long categoryId,

        @Size(max = 50, message = "城市不能超过50个字符")
        String city,

        @Size(max = 50, message = "区县不能超过50个字符")
        String district,

        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        LocalDate beginDate,

        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        LocalDate endDate,

        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize,

        Boolean hotOnly,

        PublicActivitySort sort
) {

    private static final int DEFAULT_PAGE_NUM = 1;
    private static final int DEFAULT_PAGE_SIZE = 12;

    /**
     * 为未传入的分页与排序参数设置默认值
     */
    public PublicActivityQuery {
        pageNum = pageNum == null ? DEFAULT_PAGE_NUM : pageNum;
        pageSize = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
        hotOnly = Boolean.TRUE.equals(hotOnly);
        sort = sort == null ? PublicActivitySort.HOT_FIRST : sort;
    }

    public PublicActivityQuery(
            String keyword,
            Long categoryId,
            String city,
            String district,
            LocalDate beginDate,
            LocalDate endDate,
            Integer pageNum,
            Integer pageSize
    ) {
        this(keyword, categoryId, city, district, beginDate, endDate, pageNum, pageSize, Boolean.FALSE, PublicActivitySort.HOT_FIRST);
    }
}
