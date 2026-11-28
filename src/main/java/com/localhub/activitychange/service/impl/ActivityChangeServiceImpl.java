package com.localhub.activitychange.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activitychange.domain.ActivityChange;
import com.localhub.activitychange.domain.ActivityChangeSnapshot;
import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.activitychange.service.ActivityChangeService;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.text.TextNormalizer;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ActivityChangedPayload;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.mapper.VenueMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/** 只登记历史事实和待办任务，不在修改安排时直接生成通知 */
@Service
public class ActivityChangeServiceImpl implements ActivityChangeService {
    private final ActivityChangeMapper changeMapper;
    private final OutboxEventMapper outboxMapper;
    private final VenueMapper venueMapper;
    private final JsonMapper json;
    private final Clock clock;

    public ActivityChangeServiceImpl(
            ActivityChangeMapper changeMapper,
            OutboxEventMapper outboxMapper,
            VenueMapper venueMapper,
            JsonMapper json,
            Clock clock
    ) {
        this.changeMapper = changeMapper;
        this.outboxMapper = outboxMapper;
        this.venueMapper = venueMapper;
        this.json = json;
        this.clock = clock;
    }

    /** {@inheritDoc} */
    @Override
    public ActivityChangeSnapshot snapshot(
            Activity activity,
            List<ActivitySession> sessions
    ) {
        Venue venue = venueMapper.selectById(activity.getVenueId());

        if (venue == null) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动关联的场馆不存在"
            );
        }

        return new ActivityChangeSnapshot(
                activity.getTitle(),
                new ActivityChangeSnapshot.VenueInfo(
                        venue.getId(),
                        venue.getName(),
                        venue.getCity(),
                        venue.getDistrict(),
                        venue.getAddress()
                ),
                sessions.stream()
                        .map(s -> new ActivityChangeSnapshot.SessionInfo(
                                s.getId(),
                                s.getStartTime(),
                                s.getEndTime(),
                                s.getLocationDetail()
                        ))
                        .toList()
        );
    }

    /** {@inheritDoc} */
    @Override
    public List<Long> recipients(
            Long activityId,
            Long sessionId,
            LocalDateTime now
    ) {
        return changeMapper.selectRecipients(
                activityId,
                sessionId,
                now
        );
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(
            Long activityId,
            Long sessionId,
            Long operatorId,
            String reason,
            List<String> fields,
            ActivityChangeSnapshot before,
            ActivityChangeSnapshot after,
            List<Long> recipients
    ) {
        if (operatorId == null || operatorId <= 0) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "缺少已认证的操作人"
            );
        }

        String normalizedReason = TextNormalizer.trimToNull(reason);

        if (normalizedReason == null || normalizedReason.length() > 200) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "重要变更必须填写1至200个字符的原因"
            );
        }

        if (activityId == null || activityId <= 0 || fields == null || fields.isEmpty()
                || before == null || after == null || recipients == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更记录不完整"
            );
        }

        LocalDateTime occurredAt = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );
        ActivityChange change = new ActivityChange();

        change.setActivityId(activityId);
        change.setSessionId(sessionId);
        change.setOperatorId(operatorId);
        change.setReason(normalizedReason);
        change.setChangedFields(json.writeValueAsString(fields));
        change.setBeforeData(json.writeValueAsString(before));
        change.setAfterData(json.writeValueAsString(after));
        change.setOccurredAt(occurredAt);

        if (changeMapper.insert(change) != 1 || change.getId() == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更记录保存失败"
            );
        }

        // 即使此时没人参与，也保留上面的变更记录；后台不重新查询接收人
        for (Long userId : new LinkedHashSet<>(recipients)) {
            if (userId == null || userId <= 0) {
                throw new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "变更通知接收人不合法"
                );
            }

            OutboxEvent event = new OutboxEvent();

            event.setId(UUID.randomUUID().toString());
            event.setEventType(OutboxEventType.ACTIVITY_CHANGED);
            event.setDedupKey("ACTIVITY_CHANGED:" + change.getId() + ":" + userId);
            event.setPayload(json.writeValueAsString(new ActivityChangedPayload(
                    change.getId(),
                    userId
            )));
            event.setStatus(OutboxEventStatus.PENDING);
            event.setRetryCount(0);
            event.setNextRetryAt(occurredAt);
            event.setCreatedAt(occurredAt);
            event.setUpdatedAt(occurredAt);

            if (outboxMapper.insert(event) != 1) {
                throw new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "活动变更通知任务登记失败"
                );
            }
        }
    }
}
