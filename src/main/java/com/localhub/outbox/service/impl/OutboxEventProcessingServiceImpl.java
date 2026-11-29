package com.localhub.outbox.service.impl;


import com.localhub.activitychange.domain.ActivityChange;
import com.localhub.activitychange.domain.ActivityChangeSnapshot;
import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.notification.service.NotificationService;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxProcessingClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ActivityChangedPayload;
import com.localhub.outbox.payload.ReservationConfirmedPayload;
import com.localhub.outbox.payload.WaitlistSuccessPayload;
import com.localhub.outbox.service.OutboxEventProcessingService;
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

/**
 * 在同一事务中生成站内通知并记录事件完成状态
 */
@Service
public class OutboxEventProcessingServiceImpl implements OutboxEventProcessingService {

    private static final long LEASE_SECONDS = 30;

    private final OutboxEventMapper outboxEventMapper;
    private final NotificationService notificationService;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final ActivityChangeMapper changeMapper;

    /**
     * 注入事件存储、通知业务、JSON转换与时间来源
     *
     * @param outboxEventMapper   事件数据访问接口
     * @param notificationService 通知业务接口
     * @param jsonMapper          应用JSON转换组件
     * @param clock               应用时钟
     * @param changeMapper        不可变的活动变更记录
     */
    public OutboxEventProcessingServiceImpl(
            OutboxEventMapper outboxEventMapper,
            NotificationService notificationService,
            JsonMapper jsonMapper,
            Clock clock,
            ActivityChangeMapper changeMapper
    ) {
        this.outboxEventMapper = outboxEventMapper;
        this.notificationService = notificationService;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.changeMapper = changeMapper;
    }


    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW,
            timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
    public OutboxProcessingClaim claim(String eventId) {
        if (eventId == null || eventId.isBlank()) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "待处理的事件ID不能为空");
        }

        LocalDateTime now = utcNow();
        String attemptId = UUID.randomUUID().toString();
        int claimed = outboxEventMapper.claimForProcessing(eventId, attemptId, now, now.plusSeconds(LEASE_SECONDS));
        return claimed == 1 ? new OutboxProcessingClaim(eventId, attemptId) : null;
    }

    @Override
    @Transactional(timeoutString = "${localhub.outbox.jdbc.transaction-timeout-seconds:2}")
    public boolean processOne(OutboxProcessingClaim claim) {
        if (claim == null || claim.eventId() == null || claim.eventId().isBlank()
                || claim.attemptId() == null || claim.attemptId().isBlank()) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "事件领取凭证不合法");
        }

        OutboxEvent outboxEvent = outboxEventMapper.selectByIdForUpdate(claim.eventId());
        if (outboxEvent == null
                || outboxEvent.getStatus() != OutboxEventStatus.PENDING
                || !claim.attemptId().equals(outboxEvent.getProcessingAttemptId())) {
            return false;
        }

        // 行锁持有到事务结束，处理开始后即使领取到期也须等待本事务结束。
        if (outboxEvent.getProcessingLeaseUntil() == null || !outboxEvent.getProcessingLeaseUntil().isAfter(utcNow())) {
            return false;
        }

        if (outboxEvent.getEventType() == OutboxEventType.RESERVATION_CONFIRMED) {
            var payload = jsonMapper.readValue(outboxEvent.getPayload(), ReservationConfirmedPayload.class);
            if (payload == null || payload.userId() == null || payload.userId() <= 0 || payload.orderId() == null || payload.orderId() <= 0
                    || payload.activityTitle() == null || payload.activityTitle().isBlank()
                    || !("RESERVATION_CONFIRMED:" + payload.orderId()).equals(outboxEvent.getDedupKey()))
                throw new IllegalStateException("预约事件内容不合法");
            notificationService.createReservationConfirmed(payload.userId(), payload.orderId(), payload.activityTitle(), outboxEvent.getCreatedAt());
        } else if (outboxEvent.getEventType() == OutboxEventType.ACTIVITY_CHANGED) {
            processActivityChanged(outboxEvent);
        } else if (outboxEvent.getEventType() == OutboxEventType.WAITLIST_SUCCESS) {
            processWaitlistSuccess(outboxEvent);
        } else {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "暂不支持该事件类型"
            );
        }

        // 通知和事件完成状态必须一起提交
        int updateRows = outboxEventMapper.markProcessingDone(
                claim,
                utcNow()
        );
        if (updateRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "事件Done状态更新失败"
            );
        }
        return true;
    }

    /** 保留成功发生时的名称和时间，不将迟到事件伪装成刚发生的成功 */
    private void processWaitlistSuccess(OutboxEvent outboxEvent) {
        // JSON解析失败时让异常向外传播，本次处理事务回滚
        WaitlistSuccessPayload payload = jsonMapper.readValue(
                outboxEvent.getPayload(),
                WaitlistSuccessPayload.class
        );

        validatePayload(
                outboxEvent,
                payload
        );

        // 创建通知
        notificationService.createWaitlistSuccess(
                payload.userId(),
                payload.waitlistId(),
                payload.orderId(),
                payload.activityTitle(),
                outboxEvent.getCreatedAt()
        );

    }

    /** 只读取已固定的接收人与历史快照，不查询用户此刻是否仍参与 */
    private void processActivityChanged(OutboxEvent event) {
        ActivityChangedPayload payload = jsonMapper.readValue(
                event.getPayload(),
                ActivityChangedPayload.class
        );

        if (payload == null || payload.changeId() == null || payload.changeId() <= 0
                || payload.userId() == null || payload.userId() <= 0
                || !("ACTIVITY_CHANGED:" + payload.changeId() + ":" + payload.userId()).equals(event.getDedupKey())) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更事件内容不合法"
            );
        }

        ActivityChange change = changeMapper.selectById(payload.changeId());

        if (change == null || change.getActivityId() == null || change.getActivityId() <= 0
                || change.getOccurredAt() == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更记录不存在或不完整"
            );
        }

        ActivityChangeSnapshot before = jsonMapper.readValue(
                change.getBeforeData(),
                ActivityChangeSnapshot.class
        );
        ActivityChangeSnapshot after = jsonMapper.readValue(
                change.getAfterData(),
                ActivityChangeSnapshot.class
        );
        List<String> fields = List.of(jsonMapper.readValue(
                change.getChangedFields(),
                String[].class
        ));

        if (before == null || after == null || after.title() == null || after.title().isBlank() || fields.isEmpty()) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更快照不完整"
            );
        }

        LocalDateTime previousStart = null;

        if (change.getSessionId() != null) {
            previousStart = before.sessions().stream().filter(s -> change.getSessionId().equals(s.id()))
                    .map(ActivityChangeSnapshot.SessionInfo::startTime).findFirst()
                    .orElseThrow(() -> new BusinessException(
                            ErrorCode.INTERNAL_SERVER_ERROR,
                            "变更快照缺少对应场次"
                    ));
        }

        notificationService.createActivityChanged(
                payload.userId(),
                change,
                after.title(),
                fields,
                previousStart
        );
    }


    /**
     * 校验持久化事件的必要字段及业务去重标识
     */
    private void validatePayload(
            OutboxEvent event,
            WaitlistSuccessPayload payload
    ) {
        if (payload == null
                || payload.userId() == null || payload.userId() <= 0
                || payload.waitlistId() == null || payload.waitlistId() <= 0
                || payload.orderId() == null || payload.orderId() <= 0
                || payload.activityTitle() == null
                || payload.activityTitle().isBlank()) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补成功事件内容不完整"
            );
        }

        String expectedKey =
                OutboxEventType.WAITLIST_SUCCESS.getDatabaseValue()
                        + ":" + payload.waitlistId();

        if (!expectedKey.equals(event.getDedupKey())) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "事件内容与业务去重标识不一致"
            );
        }
    }



    /**
     *
     * @return 毫秒精度的UTC时间
     */
    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );
    }


}
