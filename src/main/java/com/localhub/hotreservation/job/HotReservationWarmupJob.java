package com.localhub.hotreservation.job;

import com.localhub.hotreservation.service.HotReservationLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 启动后尽早预热；周期检查并初始化新状态，不覆盖已使用的名额
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "localhub.hot-reservation.enabled", havingValue = "true")
public class HotReservationWarmupJob {
	private static final Logger log = LoggerFactory.getLogger(HotReservationWarmupJob.class);
	private final HotReservationLifecycle lifecycle;

	public HotReservationWarmupJob(HotReservationLifecycle lifecycle) {
		this.lifecycle = lifecycle;
	}

	@Scheduled(
			initialDelayString = "${localhub.hot-reservation.initial-delay-ms:1000}",
			fixedDelayString = "${localhub.hot-reservation.warmup-interval-ms:60000}")
	public void warmup() {
		for (long id : lifecycle.hotspotSessionIds()) {
			try {
				lifecycle.warmup(id);
			} catch (RuntimeException failure) {
				log.warn("热点场次 {} 预热未完成：{}", id, failure.toString());
			}
		}
	}

	@Scheduled(
			initialDelayString = "${localhub.hot-reservation.initial-delay-ms:1000}",
			fixedDelayString = "${localhub.hot-reservation.maintenance-interval-ms:150}")
	public void maintain() {
		lifecycle.tick();
	}
}
