package com.localhub.activity.dto;

import com.localhub.common.text.TextNormalizer;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 局部修改活动时接收的请求数据
 *
 * <p>字段为 {@code null} 表示不修改，封面地址传空字符串表示清除封面</p>
 *
 * @param categoryId       活动分类ID
 * @param venueId          活动场馆ID
 * @param title            活动标题
 * @param summary          活动简介
 * @param description      活动详情
 * @param coverUrl         活动封面地址
 * @param reason           已发布活动实际发生重要变更时必填，先清理首尾空白
 * @param sessionLocations 换场馆时每个正常场次的新位置，值为null或空白表示明确清空
 */
public record UpdateActivityRequest(
        @Positive(message = "活动分类ID必须大于0")
        Long categoryId,
        @Positive(message = "活动场馆ID必须大于0")
        Long venueId,
        @Size(max = 100, message = "活动标题不能超过100个字符")
        @Pattern(regexp = "(?s).*\\S.*", message = "活动标题不能为空")
        String title,
        @Size(max = 300, message = "活动简介不能超过300个字符")
        @Pattern(regexp = "(?s).*\\S.*", message = "活动简介不能为空")
        String summary,
        @Pattern(regexp = "(?s).*\\S.*", message = "活动详情不能为空")
        String description,
        @Size(max = 500, message = "活动封面地址不能超过500个字符")
        String coverUrl,
        @Size(max = 200, message = "变更原因不能超过200个字符")
        String reason,
        Map<@Positive Long, @Size(max = 255) String> sessionLocations
) {
    public UpdateActivityRequest {
        reason = TextNormalizer.trimToNull(reason);

        if (sessionLocations != null) {
            sessionLocations = Collections.unmodifiableMap(new LinkedHashMap<>(sessionLocations));
        }
    }

    /**
     * 兼容既有Java调用，已发布的重要变更仍必须明确提供原因
     */
    public UpdateActivityRequest(
            Long categoryId,
            Long venueId,
            String title,
            String summary,
            String description,
            String coverUrl
    ) {
        this(
                categoryId,
                venueId,
                title,
                summary,
                description,
                coverUrl,
                null,
                null
        );
    }
}
