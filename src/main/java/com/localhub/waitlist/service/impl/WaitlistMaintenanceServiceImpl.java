package com.localhub.waitlist.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

/** 候补失败与失效处理，按活动共享锁、场次锁、候补写入的顺序执行 */
@Service
public class WaitlistMaintenanceServiceImpl implements WaitlistMaintenanceService {
    private final ActivitySessionMapper sessionMapper;
    private final ActivityMapper activityMapper;
    private final WaitlistEntryMapper waitlistMapper;
    private final Clock clock;

    public WaitlistMaintenanceServiceImpl(
            ActivitySessionMapper sessionMapper,
            ActivityMapper activityMapper,
            WaitlistEntryMapper waitlistMapper,
            Clock clock
    ) {
        this.sessionMapper = sessionMapper;
        this.activityMapper = activityMapper;
        this.waitlistMapper = waitlistMapper;
        this.clock = clock;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int settleSession(Long sessionId) {
        return settleSession(sessionId, FIRST_BATCH_SIZE);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int settleSession(Long sessionId, int maxRecords) {
        if (maxRecords <= 0 || maxRecords > CONTINUATION_BATCH_SIZE) {
            throw new IllegalArgumentException("候补终态清理批次上限不合法");
        }
        if (sessionId == null || sessionId <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次ID必须大于0"
            );
        }

        // 扫描和初读都只是定位线索，不能先锁场次再等待活动锁
        Long activityId = sessionMapper.selectActivityIdBySessionId(sessionId);
        if (activityId == null || activityId <= 0) {
            return 0;
        }
        Activity activity = activityMapper.selectByIdForShare(activityId);
        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "候补对应的活动不存在"
            );
        }
        ActivitySession session = sessionMapper.selectBySessionIdForUpdate(sessionId);
        if (sessionMapper.isHotSession(sessionId)) return 0; // 热点场次由有序日志统一维护
        if (session == null || !activityId.equals(session.getActivityId())) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(clock);

        // 取消原因优先于时间失效，便于向用户解释活动无法举办的原因
        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            return waitlistMapper.failWaitingBatch(
                    sessionId,
                    "活动已取消",
                    now,
                    maxRecords
            );
        }
        if (session.getStatus() == ActivitySessionStatus.CANCELLED) {
            return waitlistMapper.failWaitingBatch(
                    sessionId,
                    "场次已取消",
                    now,
                    maxRecords
            );
        }

        // CANCELLING可能回滚，不能提前把用户资格变成不可逆的FAILED
        if (activity.getStatus() != ActivityStatus.PUBLISHED
                || session.getStatus() != ActivitySessionStatus.SCHEDULED) {
            return 0;
        }
        if (!now.isBefore(session.getBookingEndTime()) || !now.isBefore(session.getStartTime())) {
            return waitlistMapper.expireWaitingBatch(
                    sessionId,
                    now,
                    maxRecords
            );
        }

        // 扫描后可能被管理员合法延长截止时间，重新检查未到期则保持WAITING
        return 0;
    }
}
