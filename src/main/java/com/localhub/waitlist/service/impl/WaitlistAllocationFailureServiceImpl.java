package com.localhub.waitlist.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.domain.OutboxEventRetryAction;
import com.localhub.outbox.domain.OutboxEventRetryLog;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxEventRetryLogMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.mapper.WaitlistAllocationFailureMapper;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.springframework.amqp.core.Message;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 关联主消费者留下的失败原因与 RabbitMQ 发来的死信 */
@Service
public class WaitlistAllocationFailureServiceImpl implements WaitlistAllocationFailureService {

    private final WaitlistAllocationFailureMapper mapper;
    private final OutboxEventMapper eventMapper;
    private final OutboxEventRetryLogMapper retryLogMapper;
    private final WaitlistAllocationService allocationService;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public WaitlistAllocationFailureServiceImpl(
            WaitlistAllocationFailureMapper mapper,
            OutboxEventMapper eventMapper,
            OutboxEventRetryLogMapper retryLogMapper,
            WaitlistAllocationService allocationService,
            JsonMapper jsonMapper,
            Clock clock
    ) {
        this.mapper = mapper;
        this.eventMapper = eventMapper;
        this.retryLogMapper = retryLogMapper;
        this.allocationService = allocationService;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordCause(
            Message message,
            UUID eventId,
            WaitlistAllocationFailureCode code,
            RuntimeException failure
    ) {
        String source = message.getMessageProperties().getConsumerQueue();

        mapper.saveCause(
                fingerprint(message, source),
                eventId == null ? eventIdFromHeader(message) : eventId.toString(),
                source,
                code.name(),
                failure.getClass().getSimpleName()
        );
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void archive(Message message) {
        // 获取x-death头集合
        var history = message.getMessageProperties().getXDeathHeader();

        var death = history == null || history.isEmpty() ? null : history.getFirst();

        String source = death == null ? null : Objects.toString(death.get("queue"), null);

        String reason = death == null ? "UNKNOWN" : Objects.toString(death.get("reason"), "UNKNOWN");

        mapper.archive(fingerprint(message, source), eventIdFromHeader(message), source, reason);
    }


    /**
     *  {@inheritDoc}
     */
    @Override
    public PageResponse<AdminWaitlistFailureResponse> listArchived(AdminWaitlistFailureQuery query) {
        String eventId = query.eventId() == null ? null : query.eventId().toString();

        long total = mapper.countArchived(eventId);

        var records = total == 0 ? List.<AdminWaitlistFailureResponse>of()
                : mapper.listArchived(eventId, query.offset(), query.pageSize());

        return PageResponse.of(total, query.pageNum(), query.pageSize(), records);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void recoverDeadLetteredEvent(Long operatorId, UUID eventId, RetryOutboxEventRequest request) {
        if (operatorId == null || operatorId <= 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "未认证的身份");
        }
        if (eventId == null || request == null || request.requestId() == null
                || request.reason() == null || request.reason().isBlank() || request.reason().length() > 200) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "参数不合法");
        }

        String eventKey = eventId.toString();
        String requestKey = request.requestId().toString();
        String reason = request.reason();
        var action = OutboxEventRetryAction.DEAD_LETTER_RECOVERY;
        var event = eventMapper.selectPublicationForUpdate(eventKey);
        if (event == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "事件不存在");
        }

        var existing = retryLogMapper.selectById(requestKey);
        if (existing != null) {
            if (existing.matches(action, eventKey, operatorId, reason)) {
                return;
            }
            throw new BusinessException(ErrorCode.CONFLICT, "该请求ID已被其他重试操作使用");
        }

        if (event.getStatus() == OutboxEventStatus.DONE) {
            throw new BusinessException(ErrorCode.CONFLICT, "该事件已完成业务处理，无需恢复");
        }
        if (event.getStatus() != OutboxEventStatus.PENDING || event.getPublishStatus() != OutboxPublishStatus.CONFIRMED) {
            throw new BusinessException(ErrorCode.CONFLICT, "只有发布已确认且待处理的事件允许消费死信恢复");
        }
        var archive = mapper.selectRecoverableArchive(eventKey);
        if (archive == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "该事件尚未确认进入可恢复的消费死信，请等待消费或核对死信归档");
        }
        Long sessionId = WaitlistCapacityAvailablePayload.parseSessionIdOrNull(jsonMapper, event.getPayload());
        if (sessionId == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "候补分配事件载荷不合法，无法恢复");
        }

        LocalDateTime now = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
        var audit = new OutboxEventRetryLog();
        audit.setId(requestKey);
        audit.setEventId(eventKey);
        audit.setOperatorId(operatorId);
        audit.setReason(reason);
        audit.setAction(action);
        audit.setPreviousRetryCount(archive.archivedCount());
        audit.setPreviousError("failureCode=%s, exceptionType=%s, brokerReason=%s".formatted(
                Objects.toString(archive.failureCode(), "UNKNOWN"),
                Objects.toString(archive.exceptionType(), "-"),
                Objects.toString(archive.brokerReason(), "UNKNOWN")));
        audit.setCreatedAt(now);
        try {
            if (retryLogMapper.insert(audit) != 1) {
                throw new IllegalStateException("消费死信恢复审计保存失败");
            }
        } catch (DuplicateKeyException duplicate) {
            throw new BusinessException(ErrorCode.CONFLICT, "该请求ID已被其他重试操作使用", duplicate);
        }

        allocationService.allocateOne(sessionId);
        if (eventMapper.markDone(eventKey, now) != 1) {
            throw new IllegalStateException("候补分配事件完成状态写入失败");
        }
    }

    // 从信息中获取消息ID
    private static String eventIdFromHeader(Message message) {
        String messageId = message.getMessageProperties().getMessageId();

        if (messageId == null) return null;

        try {
            return UUID.fromString(messageId).toString();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    // 用主队列、消息 ID 和原始正文计算 SHA-256 摘要，作为失败记录的去重键
    // 主监听器与死信监听器用同样的输入定位同一行，数据库只保存摘要，不保存正文
    private static String fingerprint(Message message, String source) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");

            digest.update(Objects.toString(source, "").getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(Objects.toString(message.getMessageProperties().getMessageId(), "")
                    .getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);

            return HexFormat.of().formatHex(digest.digest(message.getBody()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK缺少SHA-256", e);
        }
    }
}
