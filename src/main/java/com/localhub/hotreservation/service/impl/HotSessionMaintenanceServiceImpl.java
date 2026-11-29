package com.localhub.hotreservation.service.impl;

import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotPublishQueueCache;
import com.localhub.hotreservation.service.HotSessionMaintenanceService;
import com.localhub.hotreservation.service.HotSessionStateCache;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.localhub.hotreservation.domain.HotSessionPhase.*;

/** 巡检场次，按顺序结算、补发和推进排空。单场次失败由下一轮继续。 */
@Service
public class HotSessionMaintenanceServiceImpl implements HotSessionMaintenanceService {
    private static final Logger log = LoggerFactory.getLogger(HotSessionMaintenanceService.class);
    private static final int MAX_PUBLISH_RETRIES_PER_TICK = 8;
    private static final long PUBLISH_RETRY_BUDGET_MS = 500;

    private final HotReservationMapper mapper;
    private final ActivitySessionMapper sessions;
    private final WaitlistEntryMapper waitlists;
    private final HotSessionStateCache stateCache;
    private final HotPublishQueueCache publishQueue;
    private final HotCommandLog commandLog;
    private final HotReservationProperties properties;
    private final Clock clock;
    private final HotSessionLockSupport locks;
    private final HotSessionLifecycleServiceImpl lifecycle;
    private final HotSessionResources resources;
    private volatile boolean inactiveResultsFinished;

    public HotSessionMaintenanceServiceImpl(HotReservationMapper mapper, ActivitySessionMapper sessions,
                                        WaitlistEntryMapper waitlists, HotSessionStateCache stateCache,
                                            HotPublishQueueCache publishQueue,
                                        HotCommandLog commandLog, HotReservationProperties properties, Clock clock,
                                        HotSessionLockSupport locks, HotSessionLifecycleServiceImpl lifecycle,
                                        HotSessionResources resources) {
        this.mapper = mapper;
        this.sessions = sessions;
        this.waitlists = waitlists;
        this.stateCache = stateCache;
        this.publishQueue = publishQueue;
        this.commandLog = commandLog;
        this.properties = properties;
        this.clock = clock;
        this.locks = locks;
        this.lifecycle = lifecycle;
        this.resources = resources;
    }

    /** 巡检持久状态与本机日志连接。单场次异常留到下一轮重试。 */
    @Override
    public void tick() {
        if (!properties.isEnabled()) return;

        if (!inactiveResultsFinished) {
            try {
                mapper.finishInactiveResultsSync();
                inactiveResultsFinished = true;
            } catch (DataAccessException unavailable) {
                log.warn("历史热点结果收尾暂未完成：{}", unavailable.toString());
            }
        }

        List<Long> maintenance = mapper.selectMaintenanceSessionIds(LocalDateTime.now(clock).minusDays(7));
        for (long id : maintenance) {
            try {
                tickSession(id);
            } catch (RuntimeException failure) {
                log.warn("热点场次 {} 维护暂未完成：{}", id, failure.toString());
            }
        }
        Set<Long> locallyAttached = new HashSet<>(commandLog.attachedSessionIds());
        locallyAttached.removeAll(maintenance);
        for (long id : locallyAttached) {
            try {
                resources.detachInactive(id);
            } catch (RuntimeException failure) {
                log.warn("热点场次 {} 本地日志摘除暂未完成：{}", id, failure.toString());
            }
        }
    }

    /**
     * 优先推进移除和退役，再接入或修复正常场次。
     * 正常维护先同步结果、再补发。屏障时间到达且当前代无待发时才追加屏障。
     */
    private void tickSession(long id) {
        HotState state = mapper.selectState(id);
        if (state == null) return;

        if (state.phase() == DISABLING || state.phase() == DISABLED) {
            advanceRemoval(id);
            return;
        }
        if (state.phase() == RETIRING) {
            resources.retire(id);
            return;
        }

        if (!resources.attach(id)) return;

        if (state.phase() == INITIALIZING) {
            lifecycle.warmup(id);
            return;
        }

        if (state.phase() == READY && !stateCache.healthy(id)) {
            lifecycle.beginPause(id, true);
            return;
        }

        syncResults(state);
        retryPendingPublishes(id, state.generation());

        if (state.phase() == RECOVERED) {
            if (!lifecycle.hasPendingPublishes(state))
                lifecycle.resume(id);

            return;
        }

        if (state.phase().isDraining() && clock.millis() >= state.barrierAfter()) {
            // 先补发已登记申请，再往同一条日志追加屏障。
            if (lifecycle.hasPendingPublishes(state)) return;

            commandLog.publish(new HotCommand(
                    id, state.barrierId(), 0, null, HotCommand.Kind.BARRIER, null,
                    state.generation(), clock.millis(), Long.MAX_VALUE));
        }

        ActivitySession session = sessions.selectById(id);

        if (state.phase() == READY) {
            maintainReadySession(state, session);
        } else if (state.phase() == PAUSED && clock.millis() > locks.millis(session.getEndTime().plusDays(7))) {
            locks.transaction().executeWithoutResult(status -> {
                locks.lock(id);
                HotState current = mapper.selectStateForUpdate(id);
                if (current.phase() == PAUSED && !lifecycle.hasPendingPublishes(current))
                    mapper.updatePhase(id, RETIRING.name());
            });
        }
    }

    /** 加锁复查移除阶段。有待发则重新排空，否则清理 Redis 并推进阶段，随后在事务外断开本机连接。 */
    private void advanceRemoval(long id) {
        locks.transaction().executeWithoutResult(status -> {
            ActivitySession session = locks.lock(id);
            HotState current = mapper.selectStateForUpdate(id);
            if (current == null) return;
            if (current.phase() == DISABLING) {
                if (lifecycle.hasPendingPublishes(current)) {
                    lifecycle.startDrain(id, REMOVAL_DRAINING);
                    return;
                }
                stateCache.remove(id);
                mapper.finishResultsSync(id, current.generation());
                mapper.updatePhase(id, DISABLED.name());
            } else if (current.phase() == DISABLED && LocalDateTime.now(clock).isAfter(session.getEndTime().plusDays(7))) {
                mapper.updatePhase(id, RETIRING.name());
            }
        });
        resources.detachInactive(id);
    }

    /** 同步本轮的一批已提交结果。旧代次直接收尾，当前结果在 Redis 确认结算后才回写 MySQL 同步标记。 */
    private void syncResults(HotState state) {
        long id = state.sessionId();
        List<String> syncedRequestIds = new ArrayList<>();
        for (HotResult result : mapper.selectUnsyncedResults(id)) {
            if (result.generation() < state.generation() || stateCache.settle(result))
                syncedRequestIds.add(result.requestId());
        }
        if (!syncedRequestIds.isEmpty()) mapper.markResultsSynced(id, syncedRequestIds);
    }

    /** 候补需要推进时先在 Redis 领取全实例共享的每秒维护执行权，再发送同秒幂等命令。超时且无需候补维护时发起暂停。 */
    private void maintainReadySession(HotState state, ActivitySession session) {
        long id = state.sessionId();
        long waiting = waitlists.countWaitingBySessionId(id);
        long now = clock.millis();
        if (waiting > 0 && (now >= locks.millis(session.getStartTime())
                || (now < locks.millis(session.getBookingEndTime()) && session.getRemainingCapacity() > 0))) {
            Long bucket = stateCache.claimMaintain(id, state.generation());
            if (bucket == null) return;

            // 同代同一秒内使用相同申请号，由消费事务去重。
            String request = UUID.nameUUIDFromBytes(
                    (id + ":maintain:" + state.generation() + ":" + bucket).getBytes(StandardCharsets.UTF_8)
            ).toString();
            commandLog.publish(new HotCommand(
                    id, request, 0, null, HotCommand.Kind.MAINTAIN, null, state.generation(), now, Long.MAX_VALUE));
        } else if (now > locks.millis(session.getStartTime()) + properties.getPublishWindowMs()) {
            lifecycle.beginPause(id, false);
        }
    }

    /** 最多启动 8 次到期补发。500 毫秒预算只约束下一次开始，已开始的发布由客户端超时收尾。 */
    private void retryPendingPublishes(long id, long generation) {
        long started = System.nanoTime();

        for (int i = 0; i < MAX_PUBLISH_RETRIES_PER_TICK; i++) {
            // 预算时间控制何时停止启动新尝试。已经开始的发布由客户端超时收尾。
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= PUBLISH_RETRY_BUDGET_MS) break;

            HotPublishQueueCache.PublishRetry retry = publishQueue.claimDuePublish(id, generation);
            if (retry == null) break;
            HotCommand command = retry.command();
            // 沿用原截止时间，超期且首次写入日志的申请由消费者记录失败终态
            if (commandLog.publish(command)) {
                publishQueue.markAccepted(command);
            } else {
                publishQueue.deferFailedPublish(retry);
            }
        }
    }
}
