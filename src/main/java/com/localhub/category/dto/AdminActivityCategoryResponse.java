package com.localhub.category.dto;

import com.localhub.category.domain.ActivityCategoryStatus;

/**
 * 返回给管理端的活动分类数据
 *
 * @param id 分类ID
 * @param name 分类名称
 * @param iconUrl 分类图标地址
 * @param sortOrder 展示顺序
 * @param status 分类状态
 */
public record AdminActivityCategoryResponse(
        Long id,
        String name,
        String iconUrl,
        Integer sortOrder,
        ActivityCategoryStatus status
) {
}
