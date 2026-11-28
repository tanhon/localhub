package com.localhub.waitlist.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * 候补转正，每次最多创建一条预约订单
 */
@Service
public class WaitlistAllocationServiceImpl implements WaitlistAllocationService {

    private final ActivitySessionMapper activitySessionMapper;
    private final ActivityMapper activityMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final OutboxEventService outboxEventService;
    private final Clock clock;

    public WaitlistAllocationServiceImpl(
            ActivitySessionMapper activitySessionMapper,
            ActivityMapper activityMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            ReservationOrderMapper reservationOrderMapper,
            OutboxEventService outboxEventService,
            Clock clock
    ) {
        this.activitySessionMapper = activitySessionMapper;
        this.activityMapper = activityMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.outboxEventService = outboxEventService;
        this.clock = clock;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean allocateOne(Long sessionId) {
        // 检查场次参数
        if (sessionId == null || sessionId <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次ID必须大于0"
            );
        }

        // 初读只定位活动，不持有场次锁等待活动锁
        Long activityId = activitySessionMapper.selectActivityIdBySessionId(sessionId);
        if (activityId == null || activityId <= 0) {
            return false;
        }
        Activity activity = activityMapper.selectByIdForShare(activityId);

        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "候补对应的活动不存在"
            );
        }

        ActivitySession session = activitySessionMapper.selectBySessionIdForUpdate(sessionId);
        if (activitySessionMapper.isHotSession(sessionId)) return false; // 热点场次由有序日志统一维护
        if (session == null || !activityId.equals(session.getActivityId())) {
            return false;
        }

        if (activity.getStatus() != ActivityStatus.PUBLISHED
                || session.getStatus() != ActivitySessionStatus.SCHEDULED
                || session.getRemainingCapacity() <= 0) {
            return false;
        }

        // 在持有场次锁的情况下取得候补队首
        WaitlistEntry entry = waitlistEntryMapper
                .selectFirstWaitingForUpdate(sessionId);

        if (entry == null) {
            return false;
        }

        // 防御性检查，避免预约订单重复
        long confirmedCount = reservationOrderMapper
                .countConfirmedByUserIdAndSessionId(
                entry.getUserId(),
                sessionId
        );

        if (confirmedCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "候补用户已有有效预约"
            );
        }

        // 等锁和查询需要耗时，分配名额前再次读取当前时间
        LocalDateTime now = LocalDateTime.now(clock);

        if (now.isBefore(session.getBookingStartTime())
                || !now.isBefore(session.getBookingEndTime())
                || session.getStartTime().isBefore(now)) {
            return false;
        }

        // 只有仍可预约且有名额时才扣减容量
        int deductedRows = activitySessionMapper
                .decrementRemainingCapacity(
                sessionId,
                now
        );

        if (deductedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次名额或预约状态已经发生变化"
            );
        }

        // 为当前队首的用户创建正式预约订单
        ReservationOrder order = new ReservationOrder();
        order.setUserId(entry.getUserId());
        order.setSessionId(sessionId);
        order.setStatus(ReservationStatus.CONFIRMED);
        order.setReservedAt(now);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        int insertedRows = reservationOrderMapper.insert(order);

        if (insertedRows != 1 || order.getId() == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补转正时创建预约失败"
            );
        }

        // 用数据库回填的订单ID更新候补记录
        int updateRows = waitlistEntryMapper.markSuccess(
                entry.getId(),
                sessionId,
                order.getId(),
                now
        );

        if (updateRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "候补状态已变化，转正失败"
            );
        }

        // 已完成扣名额、创建订单和更新候补，再保存通知
        outboxEventService.recordWaitlistSuccess(
                entry.getUserId(),
                entry.getId(),
                order.getId(),
                activity.getTitle()
        );

        return true;
    }


}
