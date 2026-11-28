package com.localhub.activity.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.List;

/**
 * 公开活动详情预热的活动名单
 *
 * @param activityIds 需要定期预热的活动 ID
 */
@Validated
@ConfigurationProperties("localhub.activity.detail-warmup")
public record PublicActivityDetailWarmupProperties(List<@NotNull @Positive Long> activityIds) {

    public PublicActivityDetailWarmupProperties {
        activityIds = activityIds == null ? List.of() : activityIds.stream().distinct().toList();
    }

}
