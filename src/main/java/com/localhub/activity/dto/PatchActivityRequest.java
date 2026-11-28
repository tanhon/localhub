package com.localhub.activity.dto;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 局部修改活动时接收的请求数据
 *
 * <p>{@code null} 表示不修改该字段；封面地址传空字符串表示清除封面</p>
 */
public record PatchActivityRequest(
        @Positive(message = "活动分类ID必须大于0")
        Long categoryId,

        @Positive(message = "活动场馆ID必须大于0")
        Long venueId,

        @Size(min = 1, max = 100, message = "活动标题长度必须在1到100个字符之间")
        String title,

        @Size(min = 1, max = 300, message = "活动简介长度必须在1到300个字符之间")
        String summary,

        @Size(min = 1, message = "活动详情不能为空")
        String description,

        @Size(max = 500, message = "活动封面地址不能超过500个字符")
        String coverUrl
) {

    /**
     * 判断请求是否至少包含一个待修改字段
     *
     * @return 包含修改字段时返回 {@code true}
     */
    public boolean hasChanges() {
        return categoryId != null
                || venueId != null
                || title != null
                || summary != null
                || description != null
                || coverUrl != null;
    }
}
