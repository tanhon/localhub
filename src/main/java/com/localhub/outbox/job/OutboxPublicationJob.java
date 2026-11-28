package com.localhub.outbox.job;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.messaging.publisher.WaitlistAllocationPublisher;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.outbox.service.OutboxPublicationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

/**
 * 按批发布候补转正信号
 */
public class OutboxPublicationJob {

	private static final Logger log = LoggerFactory.getLogger(OutboxPublicationJob.class);
	private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
	public static final int BATCH_SIZE = 5;
	private static final long LEASE_SECONDS = 30L;

	private final OutboxEventMapper events;
	private final OutboxPublicationService publication;
	private final WaitlistAllocationPublisher publisher;
	private final JsonMapper json;
	private final Clock clock;
	private final OutboxTaskMonitor monitor;
	private final ThreadPoolTaskExecutor workers;

	public OutboxPublicationJob(
			OutboxEventMapper events,
			OutboxPublicationService publication,
			WaitlistAllocationPublisher publisher,
			JsonMapper json,
			Clock clock,
			@Qualifier("outboxPublicationExecutor") ThreadPoolTaskExecutor workers,
			OutboxTaskMonitor monitor
	) {
		this.events = events;
		this.publication = publication;
		this.publisher = publisher;
		this.json = json;
		this.clock = clock;
		this.monitor = monitor;
		this.workers = workers;
	}


	@Scheduled(
			initialDelayString = "${localhub.outbox.publication.interval-ms:5000}",
			fixedDelayString = "${localhub.outbox.publication.interval-ms:5000}"
	)
	public void run() {
		long started = monitor.roundStarted(OutboxTaskMonitor.Task.PUBLICATION);
		try {
			publishBatch();
		} finally {
			monitor.roundFinished(OutboxTaskMonitor.Task.PUBLICATION, started);
		}
	}

	private void publishBatch() {
		var executor = workers.getThreadPoolExecutor();
		if (executor.isShutdown() || Thread.currentThread().isInterrupted()) {
			return;
		}

		LocalDateTime now = LocalDateTime.ofInstant(
				clock.instant().truncatedTo(ChronoUnit.MILLIS),
				ZoneOffset.UTC
		);

		var ids = events.selectPublishCandidateIds(TYPE, now, BATCH_SIZE);
		monitor.scanned(OutboxTaskMonitor.Task.PUBLICATION);
		var candidates = new ConcurrentLinkedQueue<>(ids);
		if (workers.getCorePoolSize() == 1) {
			publishCandidates(candidates);
			return;
		}

		// 工作线程只在处理完上一条后取下一个候选 ID。
		Callable<Void> worker = () -> {
			publishCandidates(candidates);
			return null;
		};
		int activeWorkers = Math.min(workers.getCorePoolSize(), ids.size());
		try {
			for (var result : executor.invokeAll(Collections.nCopies(activeWorkers, worker))) {
				result.get();
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		} catch (RejectedExecutionException | CancellationException stopped) {
			if (!executor.isShutdown()) {
				throw stopped;
			}
		} catch (ExecutionException workerFailure) {
			throw new IllegalStateException("Outbox 发布线程异常退出", workerFailure.getCause());
		}
	}


	private void publishCandidates(Queue<String> candidates) {
		var executor = workers.getThreadPoolExecutor();
		while (!executor.isShutdown() && !Thread.currentThread().isInterrupted()) {
			String eventId = candidates.poll();
			if (eventId == null) {
				return;
			}

			try {
				publishOne(eventId);
			} catch (InterruptedException interruptedException) {
				// 退出当前调度任务，未写入结果的按有效期恢复
				Thread.currentThread().interrupt();
				return;
			} catch (RuntimeException databaseFailure) {
				// 领取或回写失败，不把数据库异常当做发送失败
				log.warn("Outbox发布状态操作失败，eventId = {}，异常类型 = {}",
						eventId, databaseFailure.getClass().getSimpleName());
			}
		}
	}


	private void publishOne(String eventId) throws InterruptedException {

		// 短事务领取
		var result = publication.claimForPublish(eventId, TYPE, LEASE_SECONDS);

		if (result.isEmpty()) {
			return;
		}

		OutboxPublicationClaim claim = result.orElseThrow();

		try {
			WaitlistCapacityAvailablePayload payload = json.readValue(
					claim.payloadJson(),
					WaitlistCapacityAvailablePayload.class
			);

			if (payload == null) {
				throw new IllegalArgumentException("候补分配事件缺少正文");
			}

			// 发送并等待确认
			publisher.publish(
					new WaitlistAllocationMessage(
							claim.eventId(),
							payload.sessionId()
					)
			);
		} catch (RuntimeException failure) {
			// 只有构造或发送异常才进入发布退避
			if (!publication.recordPublishFailure(claim, failure)) {
				log.debug("本次领取已不能登记失败，eventId = {}", claim.eventId());
			}

			return;
		}

		/*
		发送成功，但回写时数据库报错。
		回写失败不等于发送失败，需要单独判断。
		 */
		if (!publication.confirmPublished(claim)) {
			log.debug("本次领取已不能登记确认，eventId = {}", claim.eventId());
		}
	}
}
