package com.localhub.outbox.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventRetryAction;
import com.localhub.outbox.domain.OutboxEventRetryLog;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxEventRetryLogMapper;
import com.localhub.outbox.service.OutboxEventRetryService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class OutboxEventRetryServiceImpl implements OutboxEventRetryService {

    private final OutboxEventMapper eventMapper;
    private final OutboxEventRetryLogMapper retryLogMapper;
    private final Clock clock;

    public OutboxEventRetryServiceImpl(
            OutboxEventMapper eventMapper,
            OutboxEventRetryLogMapper retryLogMapper,
            Clock clock
    ) {
        this.eventMapper = eventMapper;
        this.retryLogMapper = retryLogMapper;
        this.clock = clock;
    }

    /**
     * 由Controller直接通过Spring代理调用，作为本次操作的事务入口
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retryDeadEvent(Long operatorId, UUID eventId, RetryOutboxEventRequest request) {
        retry(operatorId, eventId, request, OutboxEventRetryAction.EVENT_RETRY);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retryDeadPublication(
            Long operatorId,
            UUID eventId,
            RetryOutboxEventRequest request
    ) {
        retry(operatorId, eventId, request, OutboxEventRetryAction.PUBLICATION_RETRY);
    }

    /** 两种入口复用请求去重和审计，事件类型决定读取和恢复哪一组状态 */
    private void retry(
            Long operatorId,
            UUID eventId,
            RetryOutboxEventRequest request,
            OutboxEventRetryAction action
    ) {
        if (operatorId == null || operatorId <= 0L) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "未认证的身份"
            );
        }

        if (eventId == null
                || request == null
                || request.requestId() == null
                || request.reason() == null
                || request.reason().isBlank()
                || request.reason().length() > 200
        ) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "参数不合法"
            );
        }

        String eventKey = eventId.toString();
        String requestKey = request.requestId().toString();
        String reason = request.reason();
        boolean publication = action == OutboxEventRetryAction.PUBLICATION_RETRY;

        // 按各自的事件类型加锁，通知重试与发布重发不能互相越过边界
        OutboxEvent event = publication
                ? eventMapper.selectPublicationForUpdate(eventKey)
                : eventMapper.selectByIdForUpdate(eventKey);

        if (event == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "事件不存在"
            );
        }

        // 检查是否已经成功登记过
        OutboxEventRetryLog existing = retryLogMapper.selectById(requestKey);

        if (existing != null) {
            if (!existing.matches(action, eventKey, operatorId, reason)) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "该请求ID已被其他重试操作使用"
                );
            }

            // 即使事件已经是PENDING或DONE，也不能再次恢复
            return;
        }

        // 只有新的请求才需要检查是否允许开启一轮尝试
        if (publication && event.getStatus() == OutboxEventStatus.DONE) {
            throw new BusinessException(ErrorCode.CONFLICT, "该事件已完成业务处理，无需人工重发");
        }
        boolean dead = publication
                ? event.getPublishStatus() == OutboxPublishStatus.DEAD
                : event.getStatus() == OutboxEventStatus.DEAD;
        if (!dead) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    publication ? "只有发布状态为DEAD的事件允许人工重发，请刷新状态"
                            : "只有DEAD事件允许人工重试，请刷新状态"
            );
        }

        LocalDateTime now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );

        OutboxEventRetryLog retryLog = new OutboxEventRetryLog();
        retryLog.setId(requestKey);
        retryLog.setEventId(eventKey);
        retryLog.setOperatorId(operatorId);
        retryLog.setReason(reason);
        retryLog.setAction(action);
        // 发布次数统计领取；通知次数统计失败，审计存的是对应入口恢复前的值
        retryLog.setPreviousRetryCount(publication
                ? Math.toIntExact(event.getPublishAttemptCount())
                : event.getRetryCount());
        retryLog.setPreviousError(publication ? event.getPublishLastError() : event.getLastError());
        retryLog.setCreatedAt(now);

        int insertedRows;

        try {
            insertedRows = retryLogMapper.insert(retryLog);
        } catch (DuplicateKeyException exception) {
            // 其他事件上的并发请求可能抢先使用同一个请求ID
            // 向外抛异常回滚，不能吞掉异常后继续恢复事件
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "重试请求ID已被使用，请核对请求内容",
                    exception
            );
        }

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "人工重试记录保存失败"
            );
        }

        int restoredRows = publication
                ? eventMapper.restoreDeadPublication(eventKey, now)
                : eventMapper.restoreDeadForRetry(eventKey, now);

        if (restoredRows != 1) {
            // 抛出运行时异常，使刚插入的操作记录也一起回滚
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "事件恢复失败，请刷新状态后重试"
            );
        }
    }

}

