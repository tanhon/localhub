package com.localhub.waitlist.service.impl;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.service.InvalidWaitlistAllocationMessageException;
import com.localhub.waitlist.service.WaitlistAllocationMessageService;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;


@Service
public class WaitlistAllocationMessageServiceImpl implements WaitlistAllocationMessageService {

	private final OutboxEventMapper eventMapper;
	private final WaitlistAllocationService allocationService;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public WaitlistAllocationMessageServiceImpl(
			OutboxEventMapper eventMapper,
			WaitlistAllocationService allocationService,
			JsonMapper jsonMapper,
			Clock clock
	) {
		this.eventMapper = eventMapper;
		this.allocationService = allocationService;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void handle(UUID eventId, Long sessionId) {

		if (eventId == null
				|| sessionId == null
				|| sessionId <= 0
		) {
			throw new InvalidWaitlistAllocationMessageException(
					WaitlistAllocationFailureCode.INVALID_ARGUMENT,
					"候补分配消息参数不合法"
			);
		}

		String id = eventId.toString();
		OutboxEvent event = eventMapper.selectPublicationForUpdate(id);

		if (event == null) {
			throw new InvalidWaitlistAllocationMessageException(
					WaitlistAllocationFailureCode.EVENT_NOT_FOUND,
					"候补分配事件不存在"
			);
		}

		Long storedSessionId = WaitlistCapacityAvailablePayload.parseSessionIdOrNull(jsonMapper, event.getPayload());
		if (storedSessionId == null) {
			throw new InvalidWaitlistAllocationMessageException(
					WaitlistAllocationFailureCode.INVALID_EVENT_PAYLOAD,
					"候补分配事件缺少合法场次"
			);
		}

		if (!sessionId.equals(storedSessionId)) {
			throw new InvalidWaitlistAllocationMessageException(
					WaitlistAllocationFailureCode.SESSION_MISMATCH,
					"消息场次与原事件不一致"
			);
		}

		// 已完成的事件不再处理
		if (event.getStatus() == OutboxEventStatus.DONE) {
			return;
		}

		if (event.getStatus() != OutboxEventStatus.PENDING) {
			throw new InvalidWaitlistAllocationMessageException(
					WaitlistAllocationFailureCode.INVALID_EVENT_STATUS,
					"候补分配事件不处于待处理状态"
			);
		}

		// 触发一次分配，返回false也表示该信号已检查
		allocationService.allocateOne(storedSessionId);
		LocalDateTime now = LocalDateTime.ofInstant(
				clock.instant().truncatedTo(ChronoUnit.MILLIS),
				ZoneOffset.UTC
		);

		if (eventMapper.markDone(id, now) != 1) {
			throw new IllegalStateException("候补分配事件完成状态写入失败");
		}

	}


}
