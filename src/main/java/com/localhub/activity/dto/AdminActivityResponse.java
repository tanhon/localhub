package com.localhub.activity.dto;

import com.localhub.activity.domain.ActivityStatus;

import java.time.LocalDateTime;

/**
 * 返回给活动管理端的活动数据
 *
 * @param id 活动ID
 * @param categoryId 分类ID
 * @param venueId 场馆ID
 * @param creatorId 创建者ID
 * @param title 活动标题
 * @param summary 活动简介
 * @param description 活动详情
 * @param coverUrl 封面地址
 * @param status 活动状态
 * @param publishedAt 发布时间
 * @param createdAt 创建时间
 * @param updatedAt 更新时间
 */
public record AdminActivityResponse(
        Long id,
        Long categoryId,
        Long venueId,
        Long creatorId,
        String title,
        String summary,
        String description,
        String coverUrl,
        ActivityStatus status,
        LocalDateTime publishedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
