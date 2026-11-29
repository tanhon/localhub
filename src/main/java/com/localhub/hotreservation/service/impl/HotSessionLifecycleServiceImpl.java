package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotSessionPhase;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.HotPublishQueueCache;
import com.localhub.hotreservation.service.HotSessionLifecycleService;
import com.localhub.hotreservation.service.HotSessionStateCache;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static com.localhub.hotreservation.domain.HotSessionPhase.*;

/** 管理热点名单与阶段切换。恢复时先提交新代次，再按数据库快照预热。 */
@Service
public class HotSessionLifecycleServiceImpl implements HotSessionLifecycleService {
    private final HotReservationMapper mapper;
    private final ActivityMapper activities;
    private final WaitlistEntryMapper waitlists;
    private final HotSessionStateCache stateCache;
    private final HotPublishQueueCache publishQueue;
    private final HotReservationProperties properties;
    private final Clock clock;
    private final HotSessionLockSupport locks;
    private final HotSessionResources resources;

    public HotSessionLifecycleServiceImpl(HotReservationMapper mapper, ActivityMapper activities,
                                      WaitlistEntryMapper waitlists, HotSessionStateCache stateCache,
                                          HotPublishQueueCache publishQueue,
                                      HotReservationProperties properties, Clock clock,
                                      HotSessionLockSupport locks, HotSessionResources resources) {
        this.mapper = mapper;
        this.activities = activities;
        this.waitlists = waitlists;
        this.stateCache = stateCache;
        this.publishQueue = publishQueue;
        this.properties = properties;
        this.clock = clock;
        this.locks = locks;
        this.resources = resources;
    }

    /** 返回持久名单及尚未登记的配置场次，按场次 ID 排序。 */
    @Override
    public List<Long> hotspotSessionIds() {
        Set<Long> ids = new TreeSet<>(mapper.selectHotspotSessionIds());

        // 旧配置负责提供尚未登记的初始值，已移除的记录会挡住配置回填。
        for (long id : properties.getSessionIds()) {
            if (!ids.contains(id) && mapper.selectState(id) == null)
                ids.add(id);
        }

        return List.copyOf(ids);
    }

    /** 登记待预热场次，重新启用时推进代次。 */
    @Override
    public HotState addHotspot(long id) {
        return locks.transaction().execute(status -> {
            ActivitySession session = locks.lock(id);

            HotState state = mapper.selectStateForUpdate(id);

            if (state != null && state.phase().isLeaving()) {
                throw new BusinessException(ErrorCode.CONFLICT, "场次正在退出热点模式，请等待处理完成");
            }

            if (!canWarm(session) || (state != null && state.phase() == RETIRED)) {
                throw new BusinessException(ErrorCode.CONFLICT, "只有预约尚未截止的已发布场次可以加入热点名单");
            }

            if (state == null) {
                mapper.initializeState(id);
                mapper.updatePhase(id, PENDING.name());
            } else if (state.phase() == DISABLED) {
                mapper.nextGeneration(id);
                mapper.updatePhase(id, PENDING.name());
            }

            return mapper.selectState(id);
        });
    }

    /** 请求移除场次，仍在运行的场次先完成排空。 */
    @Override
    public HotState removeHotspot(long id) {
        return locks.transaction().execute(status -> {
            locks.lock(id);
            HotState state = mapper.selectStateForUpdate(id);

            if (state == null) {
                if (!properties.getSessionIds().contains(id)) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "场次未在热点名单中");
                }

                mapper.initializeState(id);
                mapper.updatePhase(id, DISABLED.name());
            } else {
                switch (state.phase()) {
                    case READY, INITIALIZING -> startDrain(id, REMOVAL_DRAINING);
                    case DRAINING, RECOVERY_DRAINING -> mapper.updatePhase(id, REMOVAL_DRAINING.name());
                    case PENDING -> mapper.updatePhase(id, DISABLED.name());
                    case PAUSED, RECOVERED -> mapper.updatePhase(id, DISABLING.name());
                    default -> { /* 重复移除沿用已登记的退出进度。 */ }
                }
            }

            return mapper.selectState(id);
        });
    }

    /** 在持有活动和场次排他锁时验证预热资格，要求活动已发布、场次已排期且预约尚未截止。 */
    private boolean canWarm(ActivitySession session) {
        return activities.selectById(session.getActivityId()).getStatus() == ActivityStatus.PUBLISHED
                && session.getStatus() == ActivitySessionStatus.SCHEDULED
                && LocalDateTime.now(clock).isBefore(session.getBookingEndTime());
    }

    /** 接入日志后重新加锁，以当前数据库快照初始化 Redis。 */
    @Override
    public void warmup(long id) {
        if (!properties.isEnabled()) return;

        Boolean eligible = locks.transaction().execute(status -> {
            ActivitySession session = locks.lock(id);
            HotState state = mapper.selectStateForUpdate(id);
            if (state == null || state.phase() == PENDING) {
                if (!canWarm(session)) return false;
                mapper.initializeState(id);
                mapper.updatePhase(id, INITIALIZING.name());
                return true;
            }
            return !state.phase().isLeaving() && !state.phase().isInactive();
        });
        if (!Boolean.TRUE.equals(eligible) || !resources.attach(id)) return;

        locks.transaction().executeWithoutResult(
                status -> {
                    ActivitySession s = locks.lock(id);
                    HotState state = mapper.selectStateForUpdate(id);

                    if (state.phase() != INITIALIZING) return;

                    stateCache.initialize(
                            id,
                            state.generation(),
                            s.getRemainingCapacity(),
                            waitlists.countWaitingBySessionId(id),
                            locks.millis(s.getBookingStartTime()),
                            locks.millis(s.getBookingEndTime()),
                            locks.millis(s.getStartTime()),
                            state.processedOffset()
                    );

                    if (activities.selectById(s.getActivityId()).getStatus() != ActivityStatus.PUBLISHED
                            || s.getStatus() != ActivitySessionStatus.SCHEDULED) {
                        stateCache.pause(id);
                        mapper.updatePhase(id, PAUSED.name());
                    } else {
                        mapper.updatePhase(id, READY.name());
                    }
                });
    }

    /** 关闭新申请，登记正常暂停屏障。 */
    @Override
    public void pause(long id) {
        beginPause(id, false);
    }

    /** 按管理侧锁顺序复查 READY，再按正常暂停或 Redis 恢复选择排空阶段。控制行缺失时报错。 */
    void beginPause(long id, boolean recovery) {
        locks.transaction().executeWithoutResult(
                status -> {
                    locks.lock(id);

                    HotState state = mapper.selectStateForUpdate(id);

                    if (state == null)
                        throw new BusinessException(ErrorCode.NOT_FOUND, "热点运行状态不存在");

                    if (state.phase() != READY) return;

                    startDrain(id, recovery ? RECOVERY_DRAINING : DRAINING);
                });
    }

    /** 调用方持有管理侧锁。先关闭 Redis 新登记，再在同一事务内登记屏障和最早投递时间。 */
    void startDrain(long id, HotSessionPhase phase) {
        stateCache.pause(id);

        mapper.requestBarrier(
                id,
                UUID.randomUUID().toString(),
                clock.millis() + properties.getPublishWindowMs() + 1000,
                phase.name()
        );
    }

    /** 上一代排空后提交新代次，再启动预热。 */
    @Override
    public void resume(long id) {
        locks.transaction().executeWithoutResult(
                status -> {
                    locks.lock(id);

                    HotState state = mapper.selectStateForUpdate(id);

                    if (state == null || (state.phase() != PAUSED && state.phase() != RECOVERED))
                        throw new BusinessException(ErrorCode.CONFLICT, "请等待暂停屏障完成");

                    if (hasPendingPublishes(state))
                        throw new BusinessException(ErrorCode.CONFLICT, "请等待上一代待发布申请处理完成");

                    mapper.nextGeneration(id);
                });

        warmup(id);
    }

    /** 只把 Redis 报告的正数视为仍有待发。队列缺失时允许调用方按原阶段继续恢复。 */
    boolean hasPendingPublishes(HotState state) {
        Long count = publishQueue.pendingPublishCount(state.sessionId(), state.generation());
        return count != null && count > 0;
    }
}
