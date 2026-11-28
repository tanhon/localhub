package com.localhub.category.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 修改活动分类时接收的请求数据
 */
public record UpdateActivityCategoryRequest(
        @NotBlank(message = "分类名称不能为空")
        @Size(max = 50, message = "分类名称不能超过50个字符")
        String name,

        @Size(max = 500, message = "分类图标地址不能超过500个字符")
        String iconUrl,

        @NotNull(message = "展示顺序不能为空")
        @PositiveOrZero(message = "展示顺序不能小于0")
        Integer sortOrder
) {
}
