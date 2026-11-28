package com.localhub.waitlist.config;

import com.localhub.waitlist.job.WaitlistMaintenanceJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 开启候补定时任务，关闭配置时不注册任务Bean，测试可以直接调用处理服务 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import(WaitlistMaintenanceJob.class)
@ConditionalOnProperty(
        prefix = "localhub.waitlist.maintenance",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class WaitlistSchedulingConfiguration {
}
