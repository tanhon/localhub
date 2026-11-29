package com.localhub.outbox.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.AdminOutboxEventDetailResponse;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxEventResponse;
import com.localhub.outbox.dto.AdminOutboxPublicationQuery;
import com.localhub.outbox.dto.AdminOutboxPublicationResponse;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ReservationConfirmedPayload;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.outbox.payload.WaitlistSuccessPayload;
import com.localhub.outbox.service.OutboxEventService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class OutboxEventServiceImpl implements OutboxEventService {
    /** {@inheritDoc} */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordReservationConfirmed(Long userId, Long orderId, String activityTitle) {
        if (userId == null || userId <= 0 || orderId == null || orderId <= 0
                || activityTitle == null || activityTitle.isBlank()) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "预约通知事件参数不合法");
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);

        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID().toString());
        event.setEventType(OutboxEventType.RESERVATION_CONFIRMED);
        event.setDedupKey("RESERVATION_CONFIRMED:" + orderId);
        event.setPayload(jsonMapper.writeValueAsString(new ReservationConfirmedPayload(userId, orderId, activityTitle)));
        event.setStatus(OutboxEventStatus.PENDING);
        event.setRetryCount(0); event.setNextRetryAt(now); event.setCreatedAt(now); event.setUpdatedAt(now);

        if (outboxEventMapper.insert(event) != 1) throw new IllegalStateException("预约通知事件未保存");
    }

    private final OutboxEventMapper outboxEventMapper;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    /**
     * 注入事件存储、JSON转换和时间来源
     *
     * @param outboxEventMapper
     * @param jsonMapper
     * @param clock
     */
    public OutboxEventServiceImpl(
            OutboxEventMapper outboxEventMapper,
            JsonMapper jsonMapper,
            Clock clock
    ) {
        this.outboxEventMapper = outboxEventMapper;
        this.jsonMapper = jsonMapper;
        this.clock = clock;

    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle
    ) {

        if (userId == null || userId <= 0
                || waitlistId == null || waitlistId <= 0
                || orderId == null || orderId <= 0
                || activityTitle == null || activityTitle.isBlank()
        ) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补事件参数不合法"
            );
        }

        // 只保存后台生成通知所需要的数据
        WaitlistSuccessPayload payload = new WaitlistSuccessPayload(
                userId,
                waitlistId,
                orderId,
                activityTitle
        );

        String payloadJson = jsonMapper.writeValueAsString(payload);

        // 时间统一按UTC保存，精度到毫秒
        LocalDateTime now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );

        OutboxEvent outboxEvent = new OutboxEvent();
        outboxEvent.setId(UUID.randomUUID().toString());
        outboxEvent.setEventType(OutboxEventType.WAITLIST_SUCCESS);

        // 同一条候补记录的成功事件只能登记一次
        outboxEvent.setDedupKey(
                OutboxEventType.WAITLIST_SUCCESS.getDatabaseValue()
                        + ":" + waitlistId
        );

        outboxEvent.setPayload(payloadJson);
        outboxEvent.setStatus(OutboxEventStatus.PENDING);
        outboxEvent.setRetryCount(0);
        outboxEvent.setNextRetryAt(now);
        outboxEvent.setCreatedAt(now);
        outboxEvent.setUpdatedAt(now);

        // LastError和processedAt 初始保持null
        int insertedRows = outboxEventMapper.insert(outboxEvent);

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补成功事件保存失败"
            );
        }
    }

    @Override
    public PageResponse<AdminOutboxEventResponse> listEventsForAdmin(AdminOutboxEventQuery query) {
        if (query == null
                || query.pageNum() < 1
                || query.pageSize() < 1
                || query.pageSize() > 100
        ) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "分页参数不合法"
            );
        }

        // 查询总数使用与列表相同的状态条件
        long total = outboxEventMapper.countForAdmin(query.status());

        // 没有数据或页码超出范围时，返回空列表
        if (query.offset() >= total) {
            return PageResponse.of(
                    total,
                    query.pageNum(),
                    query.pageSize(),
                    List.of()
            );
        }

        List<OutboxEvent> events = outboxEventMapper.selectPageForAdmin(
                query.status(),
                query.offset(),
                query.pageSize()
        );

        List<AdminOutboxEventResponse> records = events.stream()
                .map(this::toAdminResponse)
                .toList();

        return PageResponse.of(
                total,
                query.pageNum(),
                query.pageSize(),
                records
        );
    }

    /** {@inheritDoc} */
    @Override
    public PageResponse<AdminOutboxPublicationResponse> listPublicationsForAdmin(
            AdminOutboxPublicationQuery query
    ) {
        if (query == null || query.pageNum() < 1 || query.pageSize() < 1 || query.pageSize() > 100) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "分页参数不合法");
        }

        long total = outboxEventMapper.countPublicationsForAdmin(query.publishStatus());
        List<AdminOutboxPublicationResponse> records = query.offset() >= total
                ? List.of()
                : outboxEventMapper.selectPublicationPageForAdmin(
                        query.publishStatus(),
                        query.offset(),
                        query.pageSize()
                ).stream().map(event -> new AdminOutboxPublicationResponse(
                        event.getId(),
                        event.getEventType(),
                        event.getPublishStatus(),
                        event.getPublishAttemptCount(),
                        event.getPublishLastError(),
                        event.getNextPublishAt(),
                        event.getUpdatedAt()
                )).toList();

        return PageResponse.of(total, query.pageNum(), query.pageSize(), records);
    }

    @Override
    public AdminOutboxEventDetailResponse getEventForAdmin(UUID eventId) {
        OutboxEvent event = outboxEventMapper.selectById(eventId.toString());
        if (event == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "事件不存在");
        }

        Long sessionId = null;
        if (event.getEventType() == OutboxEventType.WAITLIST_CAPACITY_AVAILABLE) {
            sessionId = WaitlistCapacityAvailablePayload.parseSessionIdOrNull(jsonMapper, event.getPayload());
        }
        return new AdminOutboxEventDetailResponse(
                event.getId(), event.getEventType(), event.getDedupKey(), sessionId,
                event.getStatus(), event.getRetryCount(), event.getLastError(), event.getNextRetryAt(),
                event.getProcessedAt(), event.getPublishStatus(), event.getPublishAttemptCount(),
                event.getPublishLastError(), event.getNextPublishAt(), event.getCreatedAt(), event.getUpdatedAt()
        );
    }

    /**
     * {@inheritDoc}
     */
	@Override
    @Transactional(propagation = Propagation.MANDATORY)
	public void recordWaitlistCapacityAvailable(Long reservationId, Long sessionId) {

		if (reservationId == null || reservationId <=0
                || sessionId == null ||  sessionId <=0) {
            throw new IllegalArgumentException("候补分配事件参数不合法");
        }

        LocalDateTime now = LocalDateTime.ofInstant(
            clock.instant().truncatedTo(ChronoUnit.MILLIS),
            ZoneOffset.UTC
        );

        OutboxEventType eventType = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
        OutboxEvent outboxEvent = new OutboxEvent();

        outboxEvent.setId(UUID.randomUUID().toString());
        outboxEvent.setEventType(eventType);
        outboxEvent.setDedupKey(eventType.getDatabaseValue() + ":" + reservationId);
        outboxEvent.setPayload(jsonMapper.writeValueAsString(
                new WaitlistCapacityAvailablePayload(sessionId)
        ));
        outboxEvent.setStatus(OutboxEventStatus.PENDING);
        outboxEvent.setRetryCount(0);
        outboxEvent.setNextRetryAt(now);
        outboxEvent.setPublishStatus(OutboxPublishStatus.READY);
        outboxEvent.setPublishAttemptCount(0L);
        outboxEvent.setNextPublishAt(now);
        outboxEvent.setCreatedAt(now);
        outboxEvent.setUpdatedAt(now);

        if (outboxEventMapper.insert(outboxEvent) != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补分配事件保存失败"
            );
        }
	}

	/**
     * 将查询结果转换为管理端响应，不携带原始payload
     */
    private AdminOutboxEventResponse toAdminResponse(OutboxEvent event) {
        return new AdminOutboxEventResponse(
                event.getId(),
                event.getEventType(),
                event.getDedupKey(),
                event.getStatus(),
                event.getRetryCount(),
                event.getLastError(),
                event.getNextRetryAt(),
                event.getCreatedAt(),
                event.getUpdatedAt()
        );
    }
}
