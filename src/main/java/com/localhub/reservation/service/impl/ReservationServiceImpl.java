package com.localhub.reservation.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.auth.service.AccountWriteGuard;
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
import com.localhub.reservation.dto.*;
import com.localhub.common.response.PageResponse;
import java.util.List;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.reservation.service.ReservationService;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * 预约业务实现
 */
@Service
public class ReservationServiceImpl implements ReservationService {

    private final ActivityMapper activityMapper;
    private final ActivitySessionMapper activitySessionMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final OutboxEventService outboxEventService;
    private final AccountWriteGuard accountWriteGuard;
    private final Clock clock;

    private final boolean capacityEventsEnabled;


    public ReservationServiceImpl(
            AccountWriteGuard accountWriteGuard,
            ActivityMapper activityMapper,
            ActivitySessionMapper activitySessionMapper,
            ReservationOrderMapper reservationOrderMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            OutboxEventService outboxEventService,
            Clock clock,

            @Value("${localhub.waitlist.capacity-events.enabled:false}")
            boolean capacityEventsEnabled
    ) {
        this.activityMapper = activityMapper;
        this.activitySessionMapper = activitySessionMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.outboxEventService = outboxEventService;
        this.accountWriteGuard = accountWriteGuard;
        this.clock = clock;
        this.capacityEventsEnabled = capacityEventsEnabled;
    }

    /**
     * {@inheritDoc}
     *
     */
    @Override
    public PageResponse<ReservationListItemResponse> listReservations(
            Long userId,
            ReservationQuery query
    ) {
        validateUserId(userId);

        if (query == null || query.pageNum() < 1
                || query.pageSize() < 1 || query.pageSize() > 100) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "分页参数不合法"
            );
        }

        long total = reservationOrderMapper.countForUser(
                userId,
                query
        );

        if (query.offset() >= total) {
            return PageResponse.of(
                    total,
                    query.pageNum(),
                    query.pageSize(),
                    List.of()
            );
        }

        List<ReservationListItemResponse> records = reservationOrderMapper
                .selectPageForUser(
                userId,
                query,
                query.offset()
        )
                .stream()
                .map(row -> new ReservationListItemResponse(
                        row.getId(),
                        row.getSessionId(),
                        row.getActivityId(),
                        row.getActivityTitle(),
                        row.getVenueName(),
                        row.getStartTime(),
                        row.getEndTime(),
                        row.getStatus(),
                        row.getReservedAt(),
                        row.getCancelledAt(),
                        row.isHotMode()
                ))
                .toList();
        return PageResponse.of(
                total,
                query.pageNum(),
                query.pageSize(),
                records
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReservationResponse createReservation(
            Long userId,
            CreateReservationRequest request,
            String authVersion
    ) {
        validateUserId(userId);

        validateRequest(request);

        Activity activity = requireActivityForSession(request.sessionId());
        ActivitySession session = requireSession(
                request.sessionId(),
                activity.getId()
        );

        accountWriteGuard.requireCurrent(userId, authVersion);

        LocalDateTime now = LocalDateTime.now(clock);

        validateEligibility(
                activity,
                session,
                now
        );

        long confirmedOrderCount = reservationOrderMapper
                .countConfirmedByUserIdAndSessionId(
                userId,
                session.getId()
        );

        if (confirmedOrderCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "你已经预约过该场次"
            );
        }

        // 与候补申请共用场次锁，锁内检查队列，避免有效预约和候补并存或插队
        if (waitlistEntryMapper.countWaitingBySessionId(session.getId()) > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "该场次已有候补队列，请申请候补或等待候补处理"
            );
        }

        int deductedRows = activitySessionMapper
                .decrementRemainingCapacity(
                session.getId(),
                now
        );

        if (deductedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次名额不足或预约状态已变化，请刷新后重试"
            );
        }

        ReservationOrder order = buildOrder(
                userId,
                session.getId(),
                now
        );

        insertOrder(order);

        return toResponse(order);
    }

    /**
     *  {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReservationResponse cancelReservation(
            Long userId,
            Long reservationId,
            String authVersion
    ) {
        validateUserId(userId);

        validateReservationId(reservationId);

        ReservationOrder hint =
                requireOwnedReservation(
                        userId,
                        reservationId
                );

        Activity activity = requireActivityForSession(hint.getSessionId());

        ActivitySession session = requireSession(
                hint.getSessionId(),
                activity.getId()
        );

        // 初读只用于定位，等待锁和场次锁期间，订单状态可能已经改变
        ReservationOrder order = reservationOrderMapper.selectOwnedByIdForUpdate(
                userId,
                reservationId,
                session.getId()
        );

        if (order == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "预约订单不存在"
            );
        }

        accountWriteGuard.requireCurrent(userId, authVersion);

        LocalDateTime now = LocalDateTime.now(clock);

        validateCancellation(
                order,
                session,
                now
        );

        // 取消当前预约订单
        int cancelledRows = reservationOrderMapper.cancelConfirmed(
                order.getId(),
                userId,
                session.getId(),
                now
        );

        if (cancelledRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "预约状态已变化，请刷新后重试"
            );
        }

        // 恢复一个可预约名额
        handleReleasedCapacity(
                session,
                now
        );

        // 登记候补信号
        if (capacityEventsEnabled
            && waitlistEntryMapper.countWaitingBySessionId(session.getId()) > 0) {

            outboxEventService.recordWaitlistCapacityAvailable(
                    order.getId(),
                    session.getId()
            );
        }

        order.setStatus(ReservationStatus.CANCELLED);
        order.setCancelledAt(now);
        order.setUpdatedAt(now);

        return toResponse(order);
    }

    /**
     *  {@inheritDoc}
     */
    @Override
    public ReservationDetailResponse getReservationDetail(
            Long userId,
            Long reservationId
    ) {
        validateUserId(userId);
        validateReservationId(reservationId);

        // 检查订单ID和用户归属
        var row = reservationOrderMapper.selectDetailForUser(
                userId,
                reservationId
        );

        // 订单不存在或不属于当前用户
        if (row == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "预约订单不存在"
            );
        }

        return new ReservationDetailResponse(
                row.getId(),
                row.getSessionId(),
                row.getActivityId(),
                row.getActivityTitle(),
                row.getVenueName(),
                row.getCity(),
                row.getDistrict(),
                row.getAddress(),
                row.getLocationDetail(),
                row.getStartTime(),
                row.getEndTime(),
                row.getStatus(),
                row.getReservedAt(),
                row.getCancelledAt()
        );
    }

    /**
     * 防御性检查调用方传入的用户ID格式，不承担JWT验签或资源归属校验
     *
     * @param userId 当前用户ID
     */
    private void validateUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "请先登录"
            );
        }
    }

    /**
     * 校验预约请求的基本参数
     *
     * @param request 预约请求
     */
    private void validateRequest(CreateReservationRequest request) {
        if (request == null
                || request.sessionId() == null
                || request.sessionId() <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次ID必须大于0"
            );
        }
    }

    /**
     * 校验预约订单ID
     *
     * @param reservationId 预约订单ID
     */
    private void validateReservationId(Long reservationId) {
        if (reservationId == null || reservationId <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "预约订单ID必须大于0"
            );
        }
    }

    /**
     * 取得活动共享锁后锁定场次，并核验初读的归属没有变化
     *
     * @param sessionId 场次ID
     * @param activityId 已取得共享锁的活动ID
     * @return 场次实体
     */
    private ActivitySession requireSession(
            Long sessionId,
            Long activityId
    ) {
        ActivitySession session = activitySessionMapper.selectBySessionIdForUpdate(sessionId);
        activitySessionMapper.requireSynchronousSession(sessionId);
        if (session == null || !activityId.equals(session.getActivityId())) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动场次不存在"
            );
        }
        return session;
    }

    /**
     * 初读只定位活动，再取得共享锁，不得先锁场次再调用
     *
     * @param sessionId 场次ID
     * @return 已取得共享锁的活动实体
     */
    private Activity requireActivityForSession(Long sessionId) {
        Long activityId = activitySessionMapper.selectActivityIdBySessionId(sessionId);

        if (activityId == null || activityId <= 0) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动场次不存在"
            );
        }

        Activity activity = activityMapper.selectByIdForShare(activityId);

        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动不存在"
            );
        }

        return activity;
    }

    /**
     * 校验活动、场次、预约时间和剩余名额
     *
     * @param activity 活动实体
     * @param session 场次实体
     * @param now 当前时间
     */
    private void validateEligibility(
            Activity activity,
            ActivitySession session,
            LocalDateTime now
    ) {
        if (activity.getStatus() != ActivityStatus.PUBLISHED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动尚未发布或已经取消"
            );
        }

        if (session.getStatus() != ActivitySessionStatus.SCHEDULED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动场次已经取消"
            );
        }

        if (!session.getStartTime().isAfter(now)) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动场次已经开始"
            );
        }

        if (now.isBefore(session.getBookingStartTime())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "预约尚未开放"
            );
        }

        if (!now.isBefore(session.getBookingEndTime())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "预约已经截止"
            );
        }

        if (session.getRemainingCapacity() <= 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次名额不足"
            );
        }
    }

    /**
     * 构造预约成功后的订单
     *
     * @param userId 用户ID
     * @param sessionId 场次ID
     * @param now 当前时间
     * @return 待保存的订单实体
     */
    private ReservationOrder buildOrder(
            Long userId,
            Long sessionId,
            LocalDateTime now
    ) {
        ReservationOrder order = new ReservationOrder();

        order.setUserId(userId);
        order.setSessionId(sessionId);
        order.setStatus(ReservationStatus.CONFIRMED);
        order.setReservedAt(now);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        return order;
    }

    /**
     * 保存订单并将并发重复预约转换为业务异常
     *
     * @param order 待保存订单
     */
    private void insertOrder(ReservationOrder order) {
        int insertedRows;

        try {
            insertedRows = reservationOrderMapper.insert(order);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "你已经预约过该场次",
                    exception
            );
        }

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "预约订单保存失败"
            );
        }
    }

    /**
     * 将预约订单转换为响应数据
     *
     * @param order 预约订单
     * @return 预约响应
     */
    private ReservationResponse toResponse(ReservationOrder order) {
        return new ReservationResponse(
                order.getId(),
                order.getSessionId(),
                order.getStatus(),
                order.getReservedAt(),
                order.getCancelledAt()
        );
    }

    /**
     * 查询当前用户拥有的预约订单
     *
     * @param userId 当前用户ID
     * @param reservationId 预约订单ID
     * @return 当前用户拥有的预约订单
     */
    private ReservationOrder requireOwnedReservation(
            Long userId,
            Long reservationId
    ) {

        ReservationOrder order =
                reservationOrderMapper.selectById(reservationId);

        if (order == null || !userId.equals(order.getUserId())) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "预约订单不存在"
            );
        }

        return order;
    }

    /**
     * 校验预约订单是否允许取消
     *
     * @param order 预约订单
     * @param session 订单所属场次
     * @param now 当前时间
     */
    private void validateCancellation(
            ReservationOrder order,
            ActivitySession session,
            LocalDateTime now
    ) {

        if (order.getStatus() != ReservationStatus.CONFIRMED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "当前预约状态不允许取消"
            );
        }

        if (session.getStatus() != ActivitySessionStatus.SCHEDULED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动场次状态已变化，暂时不能取消预约"
            );
        }

        if (!now.isBefore(session.getBookingEndTime())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已经超过预约取消时间"
            );
        }
    }

    /**
     * 处理取消预约后释放的名额
     *
     * <p>当前版本直接恢复普通可预约名额
     * 后续在此处接入候补转正或异步名额分配器
     *
     * @param session 被释放名额的场次
     * @param now 当前时间
     */
    private void handleReleasedCapacity(
            ActivitySession session,
            LocalDateTime now
    ) {

        int releasedRows = activitySessionMapper
                .incrementRemainingCapacity(
                session.getId(),
                now
        );

        if (releasedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次状态已变化，取消预约失败"
            );
        }
    }
}
