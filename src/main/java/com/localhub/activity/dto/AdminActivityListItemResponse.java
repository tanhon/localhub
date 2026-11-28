package com.localhub.activity.dto;

import com.localhub.activity.domain.ActivityStatus;

import java.time.LocalDateTime;

/**
 * 管理端活动列表中的单条数据
 *
 * @param id 活动ID
 * @param categoryId 分类ID
 * @param categoryName 分类名称
 * @param venueId 场馆ID
 * @param venueName 场馆名称
 * @param creatorId 创建者ID
 * @param title 活动标题
 * @param summary 活动简介
 * @param coverUrl 封面地址
 * @param status 活动状态
 * @param publishedAt 发布时间
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record AdminActivityListItemResponse(
        Long id,
        Long categoryId,
        String categoryName,
        Long venueId,
        String venueName,
        Long creatorId,
        String title,
        String summary,
        String coverUrl,
        ActivityStatus status,
        LocalDateTime publishedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
