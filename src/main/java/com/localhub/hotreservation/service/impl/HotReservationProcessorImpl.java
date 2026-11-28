package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.*;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.*;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.*;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.reservation.domain.*;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.waitlist.domain.*;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.Objects;

/** 按日志顺序分配名额；活动共享锁、场次锁、控制行锁的顺序与原业务一致。 */
@Service
public class HotReservationProcessorImpl implements HotReservationProcessor {
    private static final int MAINTENANCE_PROMOTION_BATCH_SIZE = 8;
    private final HotReservationMapper mapper;
    private final ActivityMapper activities;
    private final AppUserMapper users;
    private final ActivitySessionMapper sessions;
    private final ReservationOrderMapper orders;
    private final WaitlistEntryMapper waitlists;
    private final OutboxEventService outbox;
    private final Clock clock;
    private final TransactionTemplate tx;

    public HotReservationProcessorImpl(
            HotReservationMapper mapper,
            ActivityMapper activities,
            AppUserMapper users,
            ActivitySessionMapper sessions,
            ReservationOrderMapper orders,
            WaitlistEntryMapper waitlists,
            OutboxEventService outbox,
            Clock clock,
            PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.activities = activities;
        this.users = users;
        this.sessions = sessions;
        this.orders = orders;
        this.waitlists = waitlists;
        this.outbox = outbox;
        this.clock = clock;
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 递增数据库中的消费者授权编号，然后锁住当前控制行
     */
    @Override
    public HotState claim(long id, Long expectedGeneration) {
        return tx.execute(
                status -> {
                    HotState state = mapper.selectStateForUpdate(id);
                    if (state == null || !state.canAttach()
                            || (expectedGeneration != null && state.generation() != expectedGeneration)) return null;
                    mapper.incrementConsumerFence(id);
                    return mapper.selectStateForUpdate(id);
                });
    }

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

    private static void requireConsumer(HotState state, long fence) {
        if (state == null || !state.canConsume() || fence <= 0 || state.consumerFence() != fence)
            throw new HotConsumerFencedException();
    }

    /**
     * 把热点消息处理成数据库结果
     */
    @Override
    public void process(HotCommand c, long offset, long storedAt, long fence) {
        process(c, offset, storedAt, fence, false);
    }

    @Override
    public void failCorrupt(HotCommand c, long offset, long fence) {
        process(c, offset, 0, fence, true);
    }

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
                            // 正常排空
                            if (state.phase().equals("DRAINING"))
                                mapper.updatePhase(c.sessionId(), "PAUSED");

                            // 故障恢复排空
                            if (state.phase().equals("RECOVERY_DRAINING"))
                                mapper.updatePhase(c.sessionId(), "RECOVERED");

                            // 移除热点内容的排空
                            if (state.phase().equals("REMOVAL_DRAINING"))
                                mapper.updatePhase(c.sessionId(), "DISABLING");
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

                        if (c.generation() != state.generation() || !state.acceptsUserCommands())
                            reject("申请所属代次已停止受理");

                        if (c.type() == HotCommand.Kind.MAINTAIN) {
                            maintain(activity, session, LocalDateTime.now(clock));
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

                            // 排队或补发期间账号可能变化。共享锁持有到结果与消费位置一起提交。
                            if (c.authVersion() == null
                                    || !c.authVersion().equals(users.selectEnabledAuthVersionForShare(c.userId()))) {
                                reject("账号状态已变化，请重新登录后提交新的申请");
                            }

                            LocalDateTime now = LocalDateTime.now(clock);
                            if (c.type() != HotCommand.Kind.LEAVE_WAITLIST) {
                                if (activity.getStatus() != ActivityStatus.PUBLISHED
                                        || session.getStatus() != ActivitySessionStatus.SCHEDULED)
                                    reject("活动或场次已关闭");
                                if (submitted.isBefore(session.getBookingStartTime())
                                        || !submitted.isBefore(session.getBookingEndTime())
                                        || !now.isBefore(session.getStartTime())) reject("不在有效预约时间内");
                            }

                            // 根据不同的业务类型执行指定的业务方法
                            businessId =
                                    switch (c.type()) {
                                        case RESERVE -> reserve(c.userId(), activity, session, now);
                                        case JOIN_WAITLIST -> join(c.userId(), session, now);
                                        case CANCEL_RESERVATION -> cancel(c, session, now);
                                        case LEAVE_WAITLIST -> leave(c, session, now);
                                        default -> throw new IllegalArgumentException("非法用户命令");
                                    };

                            // 每条用户命令最多转正一人，余量由维护命令继续处理。
                            allocate(activity, session, now);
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


    /**
     * 根据场次状态和时间处理候补失败、过期或后续转正
     */
    private void maintain(Activity activity, ActivitySession session, LocalDateTime now) {
        if (activity.getStatus() == ActivityStatus.CANCELLED
                || session.getStatus() == ActivitySessionStatus.CANCELLED)
            waitlists.failWaitingBySessionId(session.getId(), "活动或场次已取消", now);
        else if (!now.isBefore(session.getStartTime()))
            waitlists.expireWaitingBySessionId(session.getId(), now);
        else if (activity.getStatus() == ActivityStatus.PUBLISHED
                && session.getStatus() == ActivitySessionStatus.SCHEDULED
                && !now.isBefore(session.getBookingStartTime())) {
            // 最多转正 8 人
            for (int i = 0; i < MAINTENANCE_PROMOTION_BATCH_SIZE; i++) {
                if (!allocate(activity, session, now)) break;
            }
        }
    }

    /**
     * 直接预约活动，不包括候补转正
     */
    private long reserve(long user, Activity activity, ActivitySession session, LocalDateTime now) {
        if (waitlists.countWaitingBySessionId(session.getId()) > 0) reject("已有候补，请加入候补队列");

        if (orders.countConfirmedByUserIdAndSessionId(user, session.getId()) > 0) reject("已有有效预约");

        return createOrder(user, activity, session, now, false, null);
    }

    /**
     *  候补转正，分配剩余名额
     */
    private boolean allocate(Activity activity, ActivitySession session, LocalDateTime now) {
        if (activity.getStatus() != ActivityStatus.PUBLISHED
                || session.getStatus() != ActivitySessionStatus.SCHEDULED
                || now.isBefore(session.getBookingStartTime())
                || !now.isBefore(session.getBookingEndTime())
                || !now.isBefore(session.getStartTime())) return false;

        int remaining = sessions.selectRemainingCapacity(session.getId());

        if (remaining <= 0) return false;

        WaitlistEntry first = waitlists.selectFirstWaitingForUpdate(session.getId());

        if (first == null) return false;

        long order = createOrder(first.getUserId(), activity, session, now, true, first.getId());

        if (waitlists.markSuccess(first.getId(), session.getId(), order, now) != 1)
            throw new IllegalStateException("候补转正未写入");

        return true;
    }

    /**
     * 创建预约订单
     *
     * @return 预约订单ID
     */
    private long createOrder(
            long user,
            Activity activity,
            ActivitySession session,
            LocalDateTime now,
            boolean waitlist,
            Long waitlistId) {
        if (sessions.decrementRemainingCapacityForHotCommand(session.getId()) != 1)
            reject("场次名额不足");

        ReservationOrder order = new ReservationOrder();
        order.setUserId(user);
        order.setSessionId(session.getId());
        order.setStatus(ReservationStatus.CONFIRMED);
        order.setReservedAt(now);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        if (orders.insert(order) != 1) throw new IllegalStateException("预约订单未写入");

        if (waitlist)
            outbox.recordWaitlistSuccess(user, waitlistId, order.getId(), activity.getTitle());
        else outbox.recordReservationConfirmed(user, order.getId(), activity.getTitle());

        return order.getId();
    }

    /**
     * 加入候补队列
     *
     * @return 候补记录ID
     */
    private long join(long user, ActivitySession session, LocalDateTime now) {
        if (orders.countConfirmedByUserIdAndSessionId(user, session.getId()) > 0) reject("已有有效预约");

        if (waitlists.countWaitingByUserIdAndSessionId(user, session.getId()) > 0)
            reject("已经在候补队列中");

        if (session.getRemainingCapacity() > 0 && waitlists.countWaitingBySessionId(session.getId()) == 0)
            reject("当前仍有剩余名额，请直接预约");

        WaitlistEntry entry = new WaitlistEntry();
        entry.setUserId(user);
        entry.setSessionId(session.getId());
        entry.setStatus(WaitlistStatus.WAITING);
        entry.setJoinedAt(now);
        entry.setCreatedAt(now);
        entry.setUpdatedAt(now);

        if (waitlists.insert(entry) != 1) throw new IllegalStateException("候补记录未写入");

        return entry.getId();
    }

    /**
     * 取消预约订单，并释放名额
     *
     * @return 原订单ID
     */
    private long cancel(HotCommand c, ActivitySession session, LocalDateTime now) {
        if (c.targetId() == null
                || orders.cancelConfirmed(c.targetId(), c.userId(), session.getId(), now) != 1)
            reject("本人有效预约不存在");

        if (sessions.incrementRemainingCapacityForHotCommand(session.getId()) != 1)
            throw new IllegalStateException("热点取消无法释放容量，sessionId=" + session.getId() + " orderId=" + c.targetId());

        return c.targetId();
    }

    /**
     * 退出候补队列
     *
     * @return 原候补ID
     */
    private long leave(HotCommand c, ActivitySession session, LocalDateTime now) {
        if (c.targetId() == null
                || waitlists.cancelWaiting(c.userId(), c.targetId(), session.getId(), now) != 1)
            reject("本人有效候补不存在");

        return c.targetId();
    }

    /**
     * 抛出带业务原因的异常
     */
    private static void reject(String reason) {
        throw new BusinessException(ErrorCode.CONFLICT, reason);
    }
}
