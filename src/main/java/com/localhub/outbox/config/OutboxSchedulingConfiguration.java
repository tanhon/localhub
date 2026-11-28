package com.localhub.outbox.config;


import com.localhub.outbox.job.OutboxEventProcessingJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 *  独立控制Outbox后台处理任务的注册
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import(OutboxEventProcessingJob.class)
@ConditionalOnProperty(
        prefix = "localhub.outbox.processing",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class OutboxSchedulingConfiguration {
}

