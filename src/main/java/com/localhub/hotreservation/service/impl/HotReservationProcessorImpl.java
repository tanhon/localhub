package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;

/** 按日志顺序消费。活动共享锁、场次锁、控制行锁依次取得，结果随偏移一起提交。 */
@Service
public class HotReservationProcessorImpl implements HotReservationProcessor {
    private final HotReservationMapper mapper;
    private final ActivityMapper activities;
    private final ActivitySessionMapper sessions;
    private final WaitlistEntryMapper waitlists;
    private final HotCommandExecutor executor;
    private final Clock clock;
    private final TransactionTemplate tx;

    HotReservationProcessorImpl(HotReservationMapper mapper, ActivityMapper activities,
                                 ActivitySessionMapper sessions, WaitlistEntryMapper waitlists,
                                 HotCommandExecutor executor, Clock clock, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.activities = activities;
        this.sessions = sessions;
        this.waitlists = waitlists;
        this.executor = executor;
        this.clock = clock;
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 先锁控制行并确认订阅代次和可接入资格，再递增消费者授权编号并返回更新后的状态。 */
    @Override
    public HotState claim(long id, Long expectedGeneration) {
        return tx.execute(
                status -> {
                    HotState state = mapper.selectStateForUpdate(id);
                    if (state == null || !state.phase().canAttach()
                            || (expectedGeneration != null && state.generation() != expectedGeneration)) return null;
                    mapper.incrementConsumerFence(id);
                    return mapper.selectStateForUpdate(id);
                });
    }

    /** 在消费者授权编号有效时跳过无法关联申请的坏消息，只为尚未处理的位置推进偏移。 */
    @Override
    public boolean skipCorrupt(long id, long offset, long fence) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            HotState state = mapper.selectStateForUpdate(id);
            requireConsumer(state, fence);
            if (offset <= state.processedOffset()) return false;
            mapper.updateProcessedOffset(id, offset);
            return true;
        }));
    }

    /** 锁定控制行后确认阶段仍可消费且消费者授权编号一致，阻止已被替换的旧消费者提交。 */
    private static void requireConsumer(HotState state, long fence) {
        if (state == null || !state.phase().canConsume() || fence <= 0 || state.consumerFence() != fence)
            throw new HotConsumerFencedException();
    }

    /** 使用 Broker 消息块时间走正常消费路径，由消费事务负责幂等和发布时限校验。 */
    @Override
    public void process(HotCommand c, long offset, long storedAt, long fence) {
        process(c, offset, storedAt, fence, false);
    }

    /** 用可关联的原申请走失败结算分支，保留申请身份和原消息位置。 */
    @Override
    public void failCorrupt(HotCommand c, long offset, long fence) {
        process(c, offset, 0, fence, true);
    }

    /**
     * 按活动共享锁、场次排他锁、控制行锁的顺序进入事务，再校验消费者授权编号和偏移。
     * 已消费的消息直接跳过；业务拒绝回滚到保存点后写失败结果，系统异常整笔回滚。
     */
    private void process(HotCommand c, long offset, long storedAt, long fence, boolean corrupt) {
        tx.executeWithoutResult(
                status -> {
                    Long activityId = sessions.selectActivityIdBySessionId(c.sessionId());

                    if (activityId == null) throw new IllegalStateException("热点场次已丢失");

                    Activity activity = activities.selectByIdForShare(activityId);
                    ActivitySession session = sessions.selectBySessionIdForUpdate(c.sessionId());
                    HotState state = mapper.selectStateForUpdate(c.sessionId());

                    // 消费者授权编号和传入的编号是否一致
                    requireConsumer(state, fence);

                    // 日志处理到的位置 已处理过，不再重复
                    if (offset <= state.processedOffset()) return;

                    // 遇到屏障时
                    if (c.type() == HotCommand.Kind.BARRIER) {
                        // 确认收到的是本轮屏障，并且到达允许发送屏障的最早时间
                        if (Objects.equals(c.requestId(), state.barrierId())
                                && storedAt >= state.barrierAfter()) {
                            switch (state.phase()) {
                                case DRAINING -> mapper.updatePhase(c.sessionId(), HotSessionPhase.PAUSED.name());
                                case RECOVERY_DRAINING -> mapper.updatePhase(c.sessionId(), HotSessionPhase.RECOVERED.name());
                                case REMOVAL_DRAINING -> mapper.updatePhase(c.sessionId(), HotSessionPhase.DISABLING.name());
                                default -> { }
                            }
                        }

                        // 更新消费位置
                        mapper.updateProcessedOffset(c.sessionId(), offset);

                        return;
                    }

                    // 防止同一次申请出现在日志不同位置
                    HotResult existing = mapper.selectResult(c.sessionId(), c.requestId());

                    // 使用新的位置
                    if (existing != null) {
                        mapper.updateProcessedOffset(c.sessionId(), offset);
                        return;
                    }

                    String resultStatus = "SUCCEEDED";
                    String reason = null;
                    Long businessId = null;
                    Object savepoint = status.createSavepoint();

                    try {
                        if (corrupt) reject("持久日志中的申请内容损坏");

                        if (c.generation() != state.generation() || !state.phase().acceptsUserCommands())
                            reject("申请所属代次已停止受理");

                        if (c.type() == HotCommand.Kind.MAINTAIN) {
                            executor.maintain(activity, session, LocalDateTime.now(clock));
                        } else {
                            // Stream 时间属于消息块，允许 250ms 的块时间/节点时钟差；发送期限仍按存储时间校验。
                            if (c.userId() <= 0
                                    || c.admittedAt() > storedAt + 250
                                    || storedAt > c.publishBefore())
                                reject("申请未在发送时限内持久入队");

                            LocalDateTime submitted =
                                    LocalDateTime.ofInstant(
                                            Instant.ofEpochMilli(c.admittedAt()), clock.getZone()
                                    );

                            businessId = executor.executeUserCommand(c, activity, session, submitted);
                        }
                    } catch (BusinessException failure) {
                        if (failure.getErrorCode().getCode() >= 500) throw failure;

                        status.rollbackToSavepoint(savepoint);
                        resultStatus = "FAILED";
                        reason = failure.getMessage();
                        businessId = null;
                    } finally {
                        status.releaseSavepoint(savepoint);
                    }

                    int remaining = sessions.selectRemainingCapacity(c.sessionId());
                    long waiting = waitlists.countWaitingBySessionId(c.sessionId());

                    mapper.insertResult(
                            new HotResult(
                                    c.sessionId(),
                                    c.requestId(),
                                    c.userId(),
                                    c.type().name(),
                                    c.targetId(),
                                    c.generation(),
                                    offset,
                                    resultStatus,
                                    reason,
                                    businessId,
                                    remaining,
                                    waiting)
                    );

                    // 推进场次的消息处理进度
                    mapper.updateProcessedOffset(c.sessionId(), offset);
                });
    }

    /** 用业务冲突结束当前命令，使保存点回滚后可持久化失败原因。 */
    private static void reject(String reason) {
        throw new BusinessException(ErrorCode.CONFLICT, reason);
    }
}
