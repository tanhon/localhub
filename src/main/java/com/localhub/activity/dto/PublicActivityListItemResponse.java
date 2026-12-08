package com.localhub.activity.dto;

import java.time.LocalDateTime;

/**
 * 普通用户活动列表中的单条数据
 *
 * @param id 活动ID
 * @param title 活动标题
 * @param summary 活动简介
 * @param coverUrl 封面地址
 * @param categoryId 分类ID
 * @param categoryName 分类名称
 * @param venueId 场馆ID
 * @param venueName 场馆名称
 * @param city 城市
 * @param district 区县
 * @param address 详细地址
 * @param nextSessionStartTime 最近一个有效场次的开始时间
 */
public record PublicActivityListItemResponse(
        Long id,
        String title,
        String summary,
        String coverUrl,
        Long categoryId,
        String categoryName,
        Long venueId,
        String venueName,
        String city,
        String district,
        String address,
        LocalDateTime nextSessionStartTime,
        boolean hasHotSession
) {
    public PublicActivityListItemResponse(
            Long id,
            String title,
            String summary,
            String coverUrl,
            Long categoryId,
            String categoryName,
            Long venueId,
            String venueName,
            String city,
            String district,
            String address,
            LocalDateTime nextSessionStartTime
    ) {
        this(id, title, summary, coverUrl, categoryId, categoryName, venueId, venueName, city, district, address, nextSessionStartTime, false);
    }
}
