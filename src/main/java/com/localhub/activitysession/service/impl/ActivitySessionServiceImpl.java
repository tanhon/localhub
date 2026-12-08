package com.localhub.activitysession.service.impl;

import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitychange.domain.ActivityChangeSnapshot;
import com.localhub.activitychange.service.ActivityChangeService;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.dto.AdminActivitySessionResponse;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.text.TextNormalizer;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 活动场次业务实现
 */
@Service
public class ActivitySessionServiceImpl implements ActivitySessionService {

    private final ActivitySessionMapper activitySessionMapper;
    private final ActivityMapper activityMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final Clock clock;
    private final ActivityChangeService activityChangeService;
    private final PublicActivityDetailSnapshot publicActivityDetailSnapshot;

    public ActivitySessionServiceImpl(
            ActivitySessionMapper activitySessionMapper,
            ActivityMapper activityMapper,
            ReservationOrderMapper reservationOrderMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            Clock clock,
            ActivityChangeService activityChangeService,
            PublicActivityDetailSnapshot publicActivityDetailSnapshot
    ) {
        this.activitySessionMapper = activitySessionMapper;
        this.activityMapper = activityMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.clock = clock;
        this.activityChangeService = activityChangeService;
        this.publicActivityDetailSnapshot = publicActivityDetailSnapshot;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<AdminActivitySessionResponse> listSessionsForAdmin(Long activityId) {
        return listSessionsInternal(activityId, null);
    }

    @Override
    public List<AdminActivitySessionResponse> listSessionsForOwner(Long activityId, Long ownerId) {
        return listSessionsInternal(activityId, ownerId);
    }

    private List<AdminActivitySessionResponse> listSessionsInternal(Long activityId, Long requiredCreatorId) {
        Activity activity = requireActivity(activityId);
        assertOwner(activity, requiredCreatorId);

        return activitySessionMapper.selectList(
                        Wrappers.<ActivitySession>lambdaQuery()
                                .eq(
                                ActivitySession::getActivityId,
                                activityId
                        )
                                .orderByAsc(
                                ActivitySession::getStartTime,
                                ActivitySession::getId
                        )
                )
                .stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse createSession(
            Long activityId,
            CreateActivitySessionRequest request
    ) {
        return createSessionInternal(activityId, request, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse createSessionForOwner(
            Long activityId,
            CreateActivitySessionRequest request,
            Long ownerId
    ) {
        return createSessionInternal(activityId, request, ownerId);
    }

    private AdminActivitySessionResponse createSessionInternal(
            Long activityId,
            CreateActivitySessionRequest request,
            Long requiredCreatorId
    ) {
        // 共享锁保护活动状态，即使尚无场次也不依赖间隙锁
        Activity activity = requireActivityForShare(activityId);
        assertOwner(activity, requiredCreatorId);

        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已取消的活动不能新增场次"
            );
        }

        validateTimeOrder(
                request.startTime(),
                request.endTime(),
                request.bookingStartTime(),
                request.bookingEndTime()
        );

        LocalDateTime now = LocalDateTime.now(clock);

        validateSchedulableTime(
                activity,
                request.startTime(),
                request.bookingEndTime(),
                now
        );

        ActivitySession session = buildSession(
                activityId,
                request,
                now
        );

        int insertedRows = activitySessionMapper.insert(session);

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动场次创建失败"
            );
        }

        if (activity.getStatus() == ActivityStatus.PUBLISHED) {
            publicActivityDetailSnapshot.evictAfterCommit(activityId);
        }
        return toResponse(session);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteDraftSession(
            Long activityId,
            Long sessionId
    ) {
        deleteDraftSessionInternal(activityId, sessionId, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteDraftSessionForOwner(
            Long activityId,
            Long sessionId,
            Long ownerId
    ) {
        deleteDraftSessionInternal(activityId, sessionId, ownerId);
    }

    private void deleteDraftSessionInternal(
            Long activityId,
            Long sessionId,
            Long requiredCreatorId
    ) {
        Activity activity = requireActivityForShare(activityId);
        assertOwner(activity, requiredCreatorId);
        activitySessionMapper.selectByIdForUpdate(
                activityId,
                sessionId
        );

        if (activity.getStatus() != ActivityStatus.DRAFT) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "只有草稿活动的场次可以删除"
            );
        }

        requireSession(
                activityId,
                sessionId
        );

        long reservationCount = reservationOrderMapper.countBySessionId(sessionId);

        if (reservationCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "草稿场次存在预约记录，数据异常，不能删除"
            );
        }

        long waitlistCount = waitlistEntryMapper.countBySessionId(sessionId);

        if (waitlistCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "草稿场次存在候补记录，数据异常，不能删除"
            );
        }

        int deletedRows = activitySessionMapper.deleteDraftSession(
                activityId,
                sessionId
        );

        if (deletedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动状态已发生变化，草稿场次删除失败"
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse cancelSession(
            Long activityId,
            Long sessionId
    ) {
        return cancelSessionInternal(activityId, sessionId, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse cancelSessionForOwner(
            Long activityId,
            Long sessionId,
            Long ownerId
    ) {
        return cancelSessionInternal(activityId, sessionId, ownerId);
    }

    private AdminActivitySessionResponse cancelSessionInternal(
            Long activityId,
            Long sessionId,
            Long requiredCreatorId
    ) {
        // 活动共享锁保护父活动状态，再锁当前场次
        Activity activity = requireActivityForShare(activityId);
        assertOwner(activity, requiredCreatorId);
        ActivitySession lockedSession = requireSessionForUpdate(
                activityId,
                sessionId
        );
        LocalDateTime now = LocalDateTime.now(clock);

        validateCancellableStatus(
                activity,
                lockedSession,
                now
        );

        int startedRows = activitySessionMapper.startCancellation(
                activityId,
                sessionId,
                now
        );

        if (startedRows != 1) {
            ActivitySession session = requireSession(
                    activityId,
                    sessionId
            );

            validateCancellableStatus(
                    activity,
                    session,
                    now
            );

            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次状态已发生变化，请刷新后重试"
            );
        }

        ActivitySession session = requireSession(
                activityId,
                sessionId
        );

        long confirmedCount = reservationOrderMapper
                .countConfirmedBySessionId(sessionId);
        if (confirmedCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "该场次已有用户预约，暂时不能直接取消"
            );
        }

        long waitingCount = waitlistEntryMapper
                .countWaitingBySessionId(sessionId);
        if (waitingCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "该场次仍有用户候补，暂时不能直接取消"
            );
        }

        int completedRows = activitySessionMapper.completeCancellation(
                activityId,
                sessionId,
                now
        );
        if (completedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动场次取消失败"
            );
        }

        session.setStatus(ActivitySessionStatus.CANCELLED);
        session.setUpdatedAt(now);

        if (activity.getStatus() == ActivityStatus.PUBLISHED) {
            publicActivityDetailSnapshot.evictAfterCommit(activityId);
        }
        return toResponse(session);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse updateSession(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request
    ) {
        return updateSession(
                activityId,
                sessionId,
                request,
                null
        );
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse updateSession(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request,
            Long operatorId
    ) {
        return updateSessionInternal(activityId, sessionId, request, operatorId, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivitySessionResponse updateSessionForOwner(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request,
            Long ownerId
    ) {
        return updateSessionInternal(activityId, sessionId, request, ownerId, ownerId);
    }

    private AdminActivitySessionResponse updateSessionInternal(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request,
            Long operatorId,
            Long requiredCreatorId
    ) {
        // 共享活动锁允许不同场次并行，但会阻止活动整体变更
        Activity activity = requireActivityForShare(activityId);
        assertOwner(activity, requiredCreatorId);

        ActivitySession session = requireSessionForUpdate(
                activityId,
                sessionId
        );

        // 活动和场次是否有效
        validateModifiableStatus(
                activity,
                session
        );

        // 新的时间是否符合实际逻辑
        validateTimeOrder(
                request.startTime(),
                request.endTime(),
                request.bookingStartTime(),
                request.bookingEndTime()
        );

        LocalDateTime now = LocalDateTime.now(clock);
        boolean published = activity.getStatus() == ActivityStatus.PUBLISHED;

        if (published) {
            if (!session.getStartTime().isAfter(now) || !request.startTime().isAfter(now)) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "已开始的场次不能修改举办安排"
                );
            }

            if (!Objects.equals(
                    session.getBookingStartTime(),
                    request.bookingStartTime()
            )
                    || !Objects.equals(
                            session.getBookingEndTime(),
                            request.bookingEndTime()
                    )) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "已发布场次本轮不支持调整预约窗口"
                );
            }
        } else {
            // 草稿修改也要检查时间是否符合逻辑
            validateSchedulableTime(
                    activity,
                    request.startTime(),
                    request.bookingEndTime(),
                    now
            );
        }

        long confirmedCount = reservationOrderMapper
                .countConfirmedBySessionId(sessionId);
        boolean capacityChanged = !Objects.equals(
                session.getCapacity(),
                request.capacity()
        );

        // 场次容量有变更
        if (published && capacityChanged) {
            long waitingCount = waitlistEntryMapper
                    .countWaitingBySessionId(sessionId);

            if (waitingCount > 0 || confirmedCount > 0) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "场次已有预约或候补，暂不支持调整容量"
                );
            }
        }

        if (confirmedCount > request.capacity()) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次总名额不能小于已预约人数"
            );
        }

        // 记录变更字段
        List<String> fields = new ArrayList<>();

        if (!Objects.equals(
                session.getStartTime(),
                request.startTime()
        )) fields.add("START_TIME");

        if (!Objects.equals(
                session.getEndTime(),
                request.endTime()
        )) fields.add("END_TIME");

        if (!Objects.equals(
                session.getLocationDetail(),
                TextNormalizer.trimToNull(request.locationDetail())
        )) fields.add("LOCATION_DETAIL");


        // 已发布活动、场次是否有重要变更
        boolean importantChange = published && !fields.isEmpty();

        if (fields.isEmpty() && !capacityChanged
                && Objects.equals(
                        session.getBookingStartTime(),
                        request.bookingStartTime()
                )
                && Objects.equals(
                        session.getBookingEndTime(),
                        request.bookingEndTime()
                )) {
            return toResponse(session);
        }


        ActivityChangeSnapshot before = importantChange
                ? activityChangeService.snapshot(
                        activity,
                        List.of(session)
                ) : null;

        List<Long> recipients = importantChange
                ? activityChangeService.recipients(
                        activityId,
                        sessionId,
                        now
                ) : List.of();

        Integer previousRemaining = session.getRemainingCapacity();

        // 修改实体，而不是更新数据库
        applySessionUpdate(
                session,
                request,
                confirmedCount,
                now
        );

        // 没有修改容量则保留原先的剩余名额
        if (!capacityChanged) {
            // 改期不是补库存，不根据查询计数重新发放名额
            session.setRemainingCapacity(previousRemaining);
        }


        int updatedRows = activitySessionMapper.updateScheduledSession(
                session,
                capacityChanged
        );

        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次状态已发生变化，请刷新后重试"
            );
        }

        if (published) {
            publicActivityDetailSnapshot.evictAfterCommit(activityId);
        }

        // 重要变更需要写入通知事件
        if (importantChange) {
            activityChangeService.record(
                    activityId,
                    sessionId,
                    operatorId,
                    request.reason(),
                    fields,
                    before,
                    activityChangeService.snapshot(
                            activity,
                            List.of(session)
                    ),
                    recipients
            );
        }

        return toResponse(session);
    }

    /**
     * 查询活动，不存在时抛出统一业务异常
     *
     * @param activityId 活动ID
     * @return 活动实体
     */
    private Activity requireActivity(Long activityId) {
        Activity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动不存在"
            );
        }
        return activity;
    }

    /**
     * 查询活动下的场次，不存在或不属于该活动时抛出统一业务异常
     *
     * @param activityId 活动ID
     * @param sessionId  场次ID
     * @return 活动场次实体
     */
    private ActivitySession requireSession(
            Long activityId,
            Long sessionId
    ) {
        ActivitySession session = activitySessionMapper.selectById(sessionId);

        if (session == null || !activityId.equals(session.getActivityId())) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动场次不存在"
            );
        }

        return session;
    }

    /** 先取得活动共享锁，后续不得升级为活动排他锁 */
    private Activity requireActivityForShare(Long activityId) {
        Activity activity = activityMapper.selectByIdForShare(activityId);
        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动不存在"
            );
        }
        return activity;
    }

    private void assertOwner(Activity activity, Long requiredCreatorId) {
        if (requiredCreatorId != null
                && !Objects.equals(activity.getCreatorId(), requiredCreatorId)) {
            throw new BusinessException(
                    ErrorCode.FORBIDDEN,
                    "只能管理自己创建的活动"
            );
        }
    }

    /**
     * 查询并锁定活动下的场次，不存在时抛出统一业务异常
     *
     * <p>调用方必须开启事务，确保后续预约和候补检查完成前不会有请求修改同一场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 已加行锁的活动场次实体
     */
    private ActivitySession requireSessionForUpdate(
            Long activityId,
            Long sessionId
    ) {
        ActivitySession session = activitySessionMapper
                .selectByIdForUpdate(
                activityId,
                sessionId
        );

        if (session == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动场次不存在"
            );
        }

        activitySessionMapper.requireHotSessionsPaused(activityId);
        return session;
    }

    /**
     * 校验活动和场次状态是否允许修改
     *
     * @param activity 活动实体
     * @param session  活动场次实体
     */
    private void validateModifiableStatus(
            Activity activity,
            ActivitySession session
    ) {
        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已取消的活动不能修改场次"
            );
        }

        if (session.getStatus() == ActivitySessionStatus.CANCELLING) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "正在取消的场次不能修改"
            );
        }

        if (session.getStatus() == ActivitySessionStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已取消的场次不能修改"
            );
        }
    }

    /**
     * 校验活动和场次是否允许取消
     *
     * @param activity 活动实体
     * @param session 活动场次实体
     * @param now 当前时间
     */
    private void validateCancellableStatus(
            Activity activity,
            ActivitySession session,
            LocalDateTime now
    ) {
        if (activity.getStatus() == ActivityStatus.DRAFT) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "草稿活动的场次请直接删除"
            );
        }

        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动已取消，无需单独取消场次"
            );
        }

        if (session.getStatus() == ActivitySessionStatus.CANCELLING) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次正在取消，请勿重复操作"
            );
        }

        if (session.getStatus() == ActivitySessionStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次已经取消"
            );
        }

        if (!session.getStartTime().isAfter(now)) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已经开始的场次不能取消"
            );
        }
    }

    /**
     * 校验场次时间和预约时间的先后关系
     *
     * @param startTime        场次开始时间
     * @param endTime          场次结束时间
     * @param bookingStartTime 预约开始时间
     * @param bookingEndTime   预约结束时间
     */
    private void validateTimeOrder(
            LocalDateTime startTime,
            LocalDateTime endTime,
            LocalDateTime bookingStartTime,
            LocalDateTime bookingEndTime
    ) {
        if (!startTime.isBefore(endTime)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次开始时间必须早于结束时间"
            );
        }

        if (!bookingStartTime.isBefore(bookingEndTime)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "预约开始时间必须早于预约结束时间"
            );
        }

        if (bookingEndTime.isAfter(startTime)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "预约结束时间不能晚于场次开始时间"
            );
        }
    }

    /**
     * 根据当前时间和活动状态校验待保存的场次时间
     *
     * @param activity       活动实体
     * @param startTime      场次开始时间
     * @param bookingEndTime 预约结束时间
     * @param now            当前时间
     */
    private void validateSchedulableTime(
            Activity activity,
            LocalDateTime startTime,
            LocalDateTime bookingEndTime,
            LocalDateTime now
    ) {
        if (!startTime.isAfter(now)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次开始时间必须晚于当前时间"
            );
        }

        if (activity.getStatus() == ActivityStatus.PUBLISHED
                && !bookingEndTime.isAfter(now)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "已发布活动的场次预约结束时间必须晚于当前时间"
            );
        }
    }

    /**
     * 构造新的活动场次实体
     *
     * @param activityId 活动ID
     * @param request    创建场次请求
     * @param now        当前时间
     * @return 活动场次实体
     */
    private ActivitySession buildSession(
            Long activityId,
            CreateActivitySessionRequest request,
            LocalDateTime now
    ) {
        ActivitySession session = new ActivitySession();
        session.setActivityId(activityId);
        session.setStartTime(request.startTime());
        session.setEndTime(request.endTime());
        session.setBookingStartTime(request.bookingStartTime());
        session.setBookingEndTime(request.bookingEndTime());
        session.setLocationDetail(TextNormalizer.trimToNull(request.locationDetail()));
        session.setCapacity(request.capacity());
        session.setRemainingCapacity(request.capacity());
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        return session;
    }

    /**
     * 将修改请求应用到活动场次实体
     *
     * @param session        活动场次实体
     * @param request        修改场次请求
     * @param confirmedCount 有效预约人数
     * @param now            当前时间
     */
    private void applySessionUpdate(
            ActivitySession session,
            UpdateActivitySessionRequest request,
            long confirmedCount,
            LocalDateTime now
    ) {
        session.setStartTime(request.startTime());
        session.setEndTime(request.endTime());
        session.setBookingStartTime(request.bookingStartTime());
        session.setBookingEndTime(request.bookingEndTime());
        session.setLocationDetail(TextNormalizer.trimToNull(request.locationDetail()));
        session.setCapacity(request.capacity());
        session.setRemainingCapacity(request.capacity() - Math.toIntExact(confirmedCount)); // long类型转为int，避免静默溢出
        session.setUpdatedAt(now);
    }

    /**
     * 将活动场次实体转换为管理端响应
     *
     * @param session 活动场次实体
     * @return 管理端场次响应
     */
    private AdminActivitySessionResponse toResponse(ActivitySession session) {
        return new AdminActivitySessionResponse(
                session.getId(),
                session.getActivityId(),
                session.getStartTime(),
                session.getEndTime(),
                session.getBookingStartTime(),
                session.getBookingEndTime(),
                session.getLocationDetail(),
                session.getCapacity(),
                session.getRemainingCapacity(),
                session.getStatus(),
                session.getCreatedAt(),
                session.getUpdatedAt()
        );
    }
}
