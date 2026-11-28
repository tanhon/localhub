package com.localhub.waitlist.config;

import com.localhub.waitlist.job.WaitlistAllocationJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 独立注册候补转正任务，不依赖失败和失效清理任务的开关
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import(WaitlistAllocationJob.class)
@ConditionalOnProperty(
        prefix = "localhub.waitlist.allocation",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class WaitlistAllocationSchedulingConfiguration {
}