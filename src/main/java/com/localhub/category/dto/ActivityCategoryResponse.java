package com.localhub.category.dto;

/**
 * 返回给前端的活动分类数据
 *
 * <p>数据库中的状态和创建时间等内部字段暂时不需要暴露给首页</p>
 */
public record ActivityCategoryResponse(
        Long id,
        String name,
        String iconUrl,
        Integer sortOrder
) {
}
