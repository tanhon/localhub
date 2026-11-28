package com.localhub.activity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 创建活动时接收的请求数据
 *
 * <p>创建者ID不由前端提交，由Controller从已验证的JWT中取得</p>
 */
public record CreateActivityRequest(
        @NotNull(message = "活动分类不能为空")
        @Positive(message = "活动分类ID必须大于0")
        Long categoryId,

        @NotNull(message = "活动场馆不能为空")
        @Positive(message = "活动场馆ID必须大于0")
        Long venueId,

        @NotBlank(message = "活动标题不能为空")
        @Size(max = 100, message = "活动标题不能超过100个字符")
        String title,

        @NotBlank(message = "活动简介不能为空")
        @Size(max = 300, message = "活动简介不能超过300个字符")
        String summary,

        @NotBlank(message = "活动详情不能为空")
        String description,

        @Size(max = 500, message = "活动封面地址不能超过500个字符")
        String coverUrl
) {
}
