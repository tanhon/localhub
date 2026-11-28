package com.localhub.outbox.config;

import com.localhub.outbox.job.OutboxPublicationJob;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 *  控制候补信号发布 Job 的注册
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import(OutboxPublicationJob.class)
@ConditionalOnProperty(
		prefix = "localhub",
		name = {"messaging.rabbitmq.enabled", "outbox.publication.enabled"},
		havingValue = "true"
)
public class OutboxPublicationSchedulingConfiguration {

	/** 每轮最多派发一项任务给每个工作线程。 */
	@Bean(defaultCandidate = false)
	ThreadPoolTaskExecutor outboxPublicationExecutor(
			@Value("${localhub.outbox.publication.workers:1}") int workers
	) {
		if (workers < 1 || workers > OutboxPublicationJob.BATCH_SIZE) {
			throw new IllegalArgumentException("Outbox 发布线程数必须在 1 到 " + OutboxPublicationJob.BATCH_SIZE + " 之间");
		}

		var executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(workers);
		executor.setMaxPoolSize(workers);
		executor.setQueueCapacity(workers);
		executor.setThreadNamePrefix("localhub-outbox-publisher-");
		executor.setStrictEarlyShutdown(true);
		return executor;
	}
}
