package com.localhub.activity.config;

import com.localhub.activity.job.PublicActivityDetailWarmupJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 *  按配置注册公开活动详情预热任务
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PublicActivityDetailWarmupProperties.class)
public class PublicActivityDetailWarmupConfiguration {

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @Import(PublicActivityDetailWarmupJob.class)
    @ConditionalOnProperty(prefix = "localhub.activity.detail-warmup", name = "enabled", havingValue = "true")
    static class Scheduling {
    }

}
