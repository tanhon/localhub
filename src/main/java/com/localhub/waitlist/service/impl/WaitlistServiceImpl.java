package com.localhub.waitlist.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistListItemResponse;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.mapper.model.WaitlistListRow;
import com.localhub.waitlist.service.WaitlistService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 候补业务实现，按活动共享锁、场次锁、候补写入的顺序检查资格
 */
@Service
public class WaitlistServiceImpl implements WaitlistService {
    private final ActivitySessionMapper activitySessionMapper;
    private final ActivityMapper activityMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final AccountWriteGuard accountWriteGuard;
    private final Clock clock;

    public WaitlistServiceImpl(
            AccountWriteGuard accountWriteGuard,
            ActivitySessionMapper activitySessionMapper,
            ActivityMapper activityMapper,
            ReservationOrderMapper reservationOrderMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            Clock clock
    ) {
        this.activitySessionMapper = activitySessionMapper;
        this.activityMapper = activityMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.accountWriteGuard = accountWriteGuard;
        this.clock = clock;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WaitlistResponse apply(
            Long userId,
            CreateWaitlistRequest request,
            String authVersion
    ) {
        validateUserId(userId);
        if (request == null || request.sessionId() == null || request.sessionId() <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次ID必须大于0"
            );
        }

        Activity activity = requireActivityForSession(request.sessionId());
        ActivitySession session = requireSessionForUpdate(
                request.sessionId(),
                activity.getId()
        );

        // 时间必须在取得锁后读取，避免排队等锁期间已经超过截止时间
        accountWriteGuard.requireCurrent(userId, authVersion);

        LocalDateTime now = LocalDateTime.now(clock);

        validateEligibility(
                activity,
                session,
                now
        );

        if (reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                userId,
                session.getId()) > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "你已经预约过该场次，无需候补"
            );
        }

        if (waitlistEntryMapper.countWaitingByUserIdAndSessionId(
                userId,
                session.getId()) > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "你已经在该场次的候补队列中"
            );
        }

        // 已有队列时新用户只能排队，刚释放的名额应优先分给已有候补用户
        if (session.getRemainingCapacity() > 0
                && waitlistEntryMapper.countWaitingBySessionId(session.getId()) == 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场次仍有名额，请直接预约"
            );
        }

        WaitlistEntry entry = buildEntry(
                userId,
                session.getId(),
                now
        );

        try {
            if (waitlistEntryMapper.insert(entry) != 1) {
                throw new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "候补申请保存失败"
                );
            }
        } catch (DuplicateKeyException exception) {
            // 数据库生成列和唯一索引最终保证每个用户同一场次最多一条WAITING
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "你已经在该场次的候补队列中",
                    exception
            );
        }

        return toResponse(entry);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public PageResponse<WaitlistListItemResponse> listWaitlists(
            Long userId,
            WaitlistQuery query
    ) {
        validateUserId(userId);

        if (query == null || query.pageNum() < 1 || query.pageSize() < 1 || query.pageSize() > 100) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "分页参数不合法"
            );
        }

        long total = waitlistEntryMapper.countForUser(
                userId,
                query
        );

        // 空数据或超出末页时保留总数，跳过无意义的列表查询
        if (query.offset() >= total) {
            return PageResponse.of(
                    total,
                    query.pageNum(),
                    query.pageSize(),
                    List.of()
            );
        }

        var rows = waitlistEntryMapper.selectPageForUser(
                userId,
                query,
                query.offset()
        );

        // 查询完成后读取一次时间，当前页所有记录使用同一个判断时间
        LocalDateTime now = LocalDateTime.now(clock);

        var records = rows.stream()
                .map(row -> new WaitlistListItemResponse(
                        row.getId(),
                        row.getSessionId(),
                        row.getActivityId(),
                        row.getActivityTitle(),
                        row.getVenueName(),
                        row.getStartTime(),
                        row.getEndTime(),
                        row.getStatus(),
                        row.getJoinedAt(),
                        row.getProcessedAt(),
                        row.getReservationOrderId(),
                        row.getFailureReason(),
                        buildStatusHint(
                                row,
                                now
                        ),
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
    public WaitlistResponse cancel(
            Long userId,
            Long entryId,
            String authVersion
    ) {
        validateUserId(userId);

        if (entryId == null || entryId <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "候补ID必须大于0"
            );
        }

        WaitlistEntry hint = waitlistEntryMapper.selectOwnedById(
                userId,
                entryId
        );

        if (hint == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "候补记录不存在"
            );
        }

        Activity activity = requireActivityForSession(hint.getSessionId());
        ActivitySession session = requireSessionForUpdate(
                hint.getSessionId(),
                activity.getId()
        );
        WaitlistEntry entry = waitlistEntryMapper.selectOwnedByIdForUpdate(
                userId,
                entryId,
                session.getId()
        );

        if (entry == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "候补记录不存在"
            );
        }

        if (entry.getStatus() != WaitlistStatus.WAITING) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "当前候补状态不允许取消"
            );
        }

        accountWriteGuard.requireCurrent(userId, authVersion);

        LocalDateTime now = LocalDateTime.now(clock);

        // 等待场次锁期间可能已经转正或取消，条件更新保证旧状态不会覆盖新状态
        int cancelledRows = waitlistEntryMapper.cancelWaiting(
                userId,
                entryId,
                session.getId(),
                now
        );

        if (cancelledRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "候补状态已变化，请刷新后重试"
            );
        }

        // WAITING没有占用名额，取消只更新自身状态，不需要恢复容量
        entry.setStatus(WaitlistStatus.CANCELLED);
        entry.setProcessedAt(now);
        entry.setUpdatedAt(now);
        return toResponse(entry);
    }

    /** 初读只定位活动，取得共享锁后才能锁场次 */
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

    /** 活动锁取得后再锁定场次，防止使用失效的定位线索 */
    private ActivitySession requireSessionForUpdate(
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
     * 防御性检查调用方传入的用户ID格式，不承担JWT验签或资源归属校验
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
     * 将候补实体转为接口响应，不暴露用户ID和数据库内部字段
     */
    private WaitlistResponse toResponse(WaitlistEntry entry) {
        return new WaitlistResponse(
                entry.getId(),
                entry.getSessionId(),
                entry.getStatus(),
                entry.getJoinedAt(),
                entry.getReservationOrderId(),
                entry.getProcessedAt()
        );
    }

    /**
     * 候补与预约使用相同的开放时间区间，截止时刻不再接受申请
     *
     * @param activity 场次所属活动
     * @param session  已锁定的场次
     * @param now      取得场次锁后的当前时间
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
                    "活动场次状态不允许候补"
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
                    "候补尚未开放"
            );
        }
        if (!now.isBefore(session.getBookingEndTime())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "候补申请已经截止"
            );
        }
    }

    /**
     * 构造等待记录，处理时间和关联订单留空，转正时再补充
     */
    private WaitlistEntry buildEntry(
            Long userId,
            Long sessionId,
            LocalDateTime now
    ) {
        WaitlistEntry entry = new WaitlistEntry();
        entry.setUserId(userId);
        entry.setSessionId(sessionId);
        entry.setStatus(WaitlistStatus.WAITING);
        entry.setJoinedAt(now);
        entry.setCreatedAt(now);
        entry.setUpdatedAt(now);
        return entry;
    }

    /**
     * 根据查询结果和当前时间生成补充提示，不修改候补状态
     *
     * @param row 候补关联查询结果
     * @param now 当前列表统一使用的判断时间
     * @return 展示提示，没有额外提示时为null
     */
    private String buildStatusHint(
            WaitlistListRow row,
            LocalDateTime now
    ) {
        // 进入终态的记录保留当前状态
        if (row.getStatus() != WaitlistStatus.WAITING) {
            return null;
        }

        LocalDateTime bookingEndTime = row.getBookingEndTime();
        LocalDateTime startTime = row.getStartTime();

        // 到达预约截止时间，或者场次已经开始，默认不能转正
        boolean bookingClosed = bookingEndTime != null
                && !now.isBefore(bookingEndTime);

        boolean sessionStarted = startTime != null
                && !now.isBefore(startTime);

        if (bookingClosed || sessionStarted) {
            return "候补已截止";
        }

        // LEFT JOIN的关联信息缺失时，不误导用户认为仍有候补机会
        if (bookingEndTime == null || startTime == null) {
            return "场次时间信息暂不可用，请稍后刷新";
        }

        return null;

    }

}
