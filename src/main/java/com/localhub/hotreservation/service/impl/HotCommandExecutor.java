package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;

/** 在消费事务的保存点内执行业务，订单、候补变更和 Outbox 由处理器统一提交。 */
@Component
class HotCommandExecutor {
    private static final int MAINTENANCE_PROMOTION_BATCH_SIZE = 8;
    private static final int MAX_INVALID_HEADS = 20;
    private final AppUserMapper users;
    private final ActivitySessionMapper sessions;
    private final ReservationOrderMapper orders;
    private final WaitlistEntryMapper waitlists;
    private final OutboxEventService outbox;
    private final Clock clock;

    HotCommandExecutor(AppUserMapper users, ActivitySessionMapper sessions, ReservationOrderMapper orders,
                       WaitlistEntryMapper waitlists, OutboxEventService outbox, Clock clock) {
        this.users = users;
        this.sessions = sessions;
        this.orders = orders;
        this.waitlists = waitlists;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** 在消费保存点内复核账号和窗口，再执行业务命令。成功后尝试给队首候补分配一个名额。 */
    Long executeUserCommand(HotCommand command, Activity activity, ActivitySession session, LocalDateTime submitted) {
        // 排队期间账号可能变化，共享锁持有到消费事务提交。
        if (command.authVersion() == null
                || !command.authVersion().equals(users.selectEnabledAuthVersionForShare(command.userId()))) {
            reject("账号状态已变化，请重新登录后提交新的申请");
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (command.type() != HotCommand.Kind.LEAVE_WAITLIST) {
            if (activity.getStatus() != ActivityStatus.PUBLISHED
                    || session.getStatus() != ActivitySessionStatus.SCHEDULED)
                reject("活动或场次已关闭");
            if (submitted.isBefore(session.getBookingStartTime())
                    || !submitted.isBefore(session.getBookingEndTime())
                    || !now.isBefore(session.getStartTime())) reject("不在有效预约时间内");
        }

        long businessId = switch (command.type()) {
            case RESERVE -> reserve(command.userId(), activity, session, now);
            case JOIN_WAITLIST -> join(command.userId(), session, now);
            case CANCEL_RESERVATION -> cancel(command, session, now);
            case LEAVE_WAITLIST -> leave(command, session, now);
            default -> throw new IllegalArgumentException("非法用户命令");
        };
        // 用户命令最多转正一人，余量由维护命令继续处理。
        allocate(activity, session, now);
        return businessId;
    }

    /** 按活动和场次状态终止候补、开场后将候补过期，或在仍可预约时最多转正 8 人。 */
    void maintain(Activity activity, ActivitySession session, LocalDateTime now) {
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

    /** 候补队列为空且用户无有效订单时直接建单，返回正式预约 ID。 */
    private long reserve(long user, Activity activity, ActivitySession session, LocalDateTime now) {
        if (waitlists.countWaitingBySessionId(session.getId()) > 0) reject("已有候补，请加入候补队列");

        if (orders.countConfirmedByUserIdAndSessionId(user, session.getId()) > 0) reject("已有有效预约");

        return createOrder(user, activity, session, now, false, null);
    }

    /** 在有效预约窗口中锁定第一条候补并建单。窗口关闭、无余量或队列为空时返回 false。 */
    private boolean allocate(Activity activity, ActivitySession session, LocalDateTime now) {
        if (activity.getStatus() != ActivityStatus.PUBLISHED
                || session.getStatus() != ActivitySessionStatus.SCHEDULED
                || now.isBefore(session.getBookingStartTime())
                || !now.isBefore(session.getBookingEndTime())
                || !now.isBefore(session.getStartTime())) return false;

        int remaining = sessions.selectRemainingCapacity(session.getId());

        if (remaining <= 0) return false;

        Long sessionId = session.getId();
        for (int skipped = 0; skipped < MAX_INVALID_HEADS; skipped++) {
            WaitlistEntry first = waitlists.selectFirstWaitingForUpdate(sessionId);
            if (first == null) return false;
            Long userId = first.getUserId();
            if (users.selectEnabledAuthVersionForShare(userId) == null) {
                waitlists.markFailed(first.getId(), sessionId, "账号已禁用，无法候补转正", LocalDateTime.now(clock));
                continue;
            }
            if (orders.countConfirmedByUserIdAndSessionId(userId, sessionId) > 0) {
                waitlists.markFailed(first.getId(), sessionId, "已有有效预约，候补自动终止", LocalDateTime.now(clock));
                continue;
            }
            LocalDateTime promotionTime = LocalDateTime.now(clock);
            if (!promotionTime.isBefore(session.getBookingEndTime()) || !promotionTime.isBefore(session.getStartTime()))
                return false;
            long order = createOrder(userId, activity, session, promotionTime, true, first.getId());
            if (waitlists.markSuccess(first.getId(), sessionId, order, promotionTime) != 1)
                throw new IllegalStateException("候补转正未写入");
            return true;
        }
        return false;
    }

    /** 在消费事务内扣减场次余量、插入订单和对应的 Outbox 事件，返回新订单 ID。 */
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

    /** 排除已预约和重复候补。仅在没有余量或已有候补队列时追加本人记录并返回其 ID。 */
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

    /** 取消本人有效订单，再释放一个名额。释放失败时让整笔消费事务回滚并重试。 */
    private long cancel(HotCommand c, ActivitySession session, LocalDateTime now) {
        if (c.targetId() == null
                || orders.cancelConfirmed(c.targetId(), c.userId(), session.getId(), now) != 1)
            reject("本人有效预约不存在");

        if (sessions.incrementRemainingCapacityForHotCommand(session.getId()) != 1)
            throw new IllegalStateException("热点取消无法释放容量，sessionId=" + session.getId() + " orderId=" + c.targetId());

        return c.targetId();
    }

    /** 退出本人仍在等待的候补并返回原记录 ID。该命令允许在开场后执行。 */
    private long leave(HotCommand c, ActivitySession session, LocalDateTime now) {
        if (c.targetId() == null
                || waitlists.cancelWaiting(c.userId(), c.targetId(), session.getId(), now) != 1)
            reject("本人有效候补不存在");

        return c.targetId();
    }

    /** 抛出可记录的业务冲突，由处理器回滚到保存点并写入失败终态。 */
    private static void reject(String reason) {
        throw new BusinessException(ErrorCode.CONFLICT, reason);
    }
}
