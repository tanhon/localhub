package com.localhub.outbox.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxProcessingClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxEventFailureService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 独立保存事件失败次数、下次处理时间及停止重试状态
 */
@Service
public class OutboxEventFailureServiceImpl implements OutboxEventFailureService {

    // 重试需等待的时间
    private static final long[] RETRY_DELAYS_SECONDS = {10, 30, 60, 120};

    // 五次尝试失败后停止重试
    private static final int MAX_RECORDED_FAILURES =
            RETRY_DELAYS_SECONDS.length + 1;

    private final OutboxEventMapper outboxEventMapper;
    private final Clock clock;

    /**
     * 注入事件存储和应用时钟
     *
     * @param outboxEventMapper 事件数据访问接口
     * @param clock             应用时钟
     */
    public OutboxEventFailureServiceImpl(
            OutboxEventMapper outboxEventMapper,
            Clock clock
    ) {
        this.outboxEventMapper = outboxEventMapper;
        this.clock = clock;
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW,
            timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
    public boolean recordFailure(OutboxProcessingClaim claim, RuntimeException failure) {

        if (claim == null || claim.eventId() == null || claim.eventId().isBlank()
                || claim.attemptId() == null || claim.attemptId().isBlank() || failure == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "事件失败记录参数不合法"
            );
        }

        // 重新取得锁，不能直接使用处理失败前读取的旧状态
        OutboxEvent outboxEvent = outboxEventMapper.selectByIdForUpdate(claim.eventId());

        if (outboxEvent == null
                || outboxEvent.getStatus() != OutboxEventStatus.PENDING
                || !claim.attemptId().equals(outboxEvent.getProcessingAttemptId())) {
            return false;
        }

        Integer oldRetryCount = outboxEvent.getRetryCount();

        if (oldRetryCount == null
                || oldRetryCount < 0
                || oldRetryCount >= MAX_RECORDED_FAILURES) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "待处理的事件失败计数异常"
            );
        }

        int newRetryCount = oldRetryCount + 1;

        LocalDateTime now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );

        boolean stopRetrying = newRetryCount >= MAX_RECORDED_FAILURES;

        outboxEvent.setRetryCount(newRetryCount);
        outboxEvent.setStatus(stopRetrying ? OutboxEventStatus.DEAD : OutboxEventStatus.PENDING);

        if (stopRetrying) {
            // DEAD不再参与自动扫描
            outboxEvent.setNextRetryAt(now);
        } else {
            // PENDING则再次重试
            long delaySeconds = RETRY_DELAYS_SECONDS[newRetryCount - 1];

            outboxEvent.setNextRetryAt(now.plusSeconds(delaySeconds));
        }

        // 不直接保存异常message，避免写入敏感信息
        outboxEvent.setLastError(failure.getClass().getSimpleName());

        outboxEvent.setUpdatedAt(now);

        int updatedRows = outboxEventMapper.markFailure(
                outboxEvent,
                oldRetryCount,
                claim.attemptId()
        );

        if(updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "事件失败信息保存失败"
            );
        }

        return true;
    }
}
