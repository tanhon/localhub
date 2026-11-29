package com.localhub.outbox.service.impl;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxPublicationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

@Service
public class OutboxPublicationServiceImpl implements OutboxPublicationService {

	// 单条事件自动发布允许的最大领取次数
	private static final int MAX_PUBLISH_ATTEMPTS = 5;
	// 记录失败后到下一次允许领取之间的等待秒数
	private static final long PUBLISH_RETRY_DELAY_SECONDS = 10L;

	private final OutboxEventMapper eventMapper;
	private final Clock clock;

	/**
	 * 注入事件Mapper和项目已有的时间来源
	 *
	 * @param eventMapper Outbox事件数据访问对象
	 * @param clock 可在测试中替换的时钟
	 */
	public OutboxPublicationServiceImpl(
			OutboxEventMapper eventMapper,
			Clock clock
	) {
		this.eventMapper = eventMapper;
		this.clock = clock;
	}

	/**
	 * 在同一事务中领取事件，并读回本次发送所需的数据
	 *
	 * @param eventId 候选事件ID
	 * @param eventType 本次允许领取的事件类型
	 * @param leaseSeconds 领取有效期的秒数，由调用方给定且必须为正数
	 * @return 领到时返回领取凭证，未领到时返回Optional.empty()
	 */
	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED,
			timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
	// Optional 表示有领取结果或没有领取结果，Job 遇到空值就跳过，不当作发送失败，也不能继续发消息
	public Optional<OutboxPublicationClaim> claimForPublish(
			String eventId,
			OutboxEventType eventType,
			long leaseSeconds
	) {
		if (eventId == null
				|| eventId.isBlank()
				|| eventType == null
				|| leaseSeconds <= 0) {
			throw new IllegalArgumentException("发布领取参数不合法");
		}

		LocalDateTime now = utcNow();

		String attemptId = UUID.randomUUID().toString();

		int claimedRows = eventMapper.tryClaimForPublish(
				eventId,
				eventType,
				attemptId,
				now,
				now.plusSeconds(leaseSeconds),
				MAX_PUBLISH_ATTEMPTS
		);

		if (claimedRows == 0) {
			// 只关闭已到时间且领取次数耗尽的记录
			eventMapper.markPublishExhausted(
					eventId,
					eventType,
					MAX_PUBLISH_ATTEMPTS,
					now
			);
			return Optional.empty();
		}

		// 更新已持有该行的锁，在同一事务中读回正文
		OutboxEvent event = eventMapper.selectById(eventId);
		return Optional.of(new OutboxPublicationClaim(
				event.getId(),
				event.getEventType(),
				attemptId,
				event.getPayload()
		));
	}

	/**
	 * 在收到发布确认且没有退回后，尝试登记成功
	 *
	 * @param claim 本次发送使用的领取凭证
	 * @return true表示已登记，false表示该尝试已不能回写
	 */
	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED,
			timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
	public boolean confirmPublished(OutboxPublicationClaim claim) {
		return eventMapper.markPublishConfirmed(
				claim.eventId(),
				claim.eventType(),
				claim.attemptId(),
				utcNow()
		) == 1;
	}

	/** {@inheritDoc} */
	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED,
			timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
	public boolean recordPublishFailure(
			OutboxPublicationClaim claim,
			RuntimeException failure
	) {
		if (claim == null || failure == null) {
			throw new IllegalArgumentException("发布失败登记参数不合法");
		}

		LocalDateTime now = utcNow();

		// 只保存异常类型，不直接保存可能包含敏感内容的异常消息
		String errorSummary = failure.getClass().getSimpleName();

		return eventMapper.markPublishFailed(
				claim.eventId(),
				claim.eventType(),
				claim.attemptId(),
				MAX_PUBLISH_ATTEMPTS,
				now.plusSeconds(PUBLISH_RETRY_DELAY_SECONDS),
				errorSummary,
				now
		) == 1;
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED,
			timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
	public boolean recordInvalidPayload(OutboxPublicationClaim claim) {
		return eventMapper.markPublishDead(claim, utcNow()) == 1;
	}

	/**
	 * 获取与数据库一致的UTC毫秒时间
	 */
	private LocalDateTime utcNow() {
		return LocalDateTime.ofInstant(
				clock.instant().truncatedTo(ChronoUnit.MILLIS),
				ZoneOffset.UTC
		);
	}

}
