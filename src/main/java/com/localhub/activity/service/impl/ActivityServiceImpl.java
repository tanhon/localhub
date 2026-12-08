package com.localhub.activity.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.dto.AdminActivityListItemResponse;
import com.localhub.activity.dto.AdminActivityQuery;
import com.localhub.activity.dto.AdminActivityResponse;
import com.localhub.activity.dto.CreateActivityRequest;
import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.dto.PublicActivityListItemResponse;
import com.localhub.activity.dto.PublicActivityQuery;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.mapper.model.AdminActivityListRow;
import com.localhub.activity.mapper.model.PublicActivityDetailRow;
import com.localhub.activity.mapper.model.PublicActivityListRow;
import com.localhub.activity.mapper.model.PublicActivityLiveRow;
import com.localhub.activity.mapper.model.PublicActivitySearchCriteria;
import com.localhub.activity.service.ActivityService;
import com.localhub.activity.service.PublicActivityDetailCache;
import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activitychange.domain.ActivityChangeSnapshot;
import com.localhub.activitychange.service.ActivityChangeService;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.dto.PublicActivitySessionResponse;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.category.domain.ActivityCategory;
import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.common.text.TextNormalizer;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 活动业务实现
 */
@Service
public class ActivityServiceImpl implements ActivityService {

    private final ActivityMapper activityMapper;
    private final ActivityCategoryMapper activityCategoryMapper;
    private final VenueMapper venueMapper;
    private final ActivitySessionMapper activitySessionMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final Clock clock;
    private final ActivityChangeService activityChangeService;
    private final PublicActivityDetailCache publicActivityDetailCache;
    private final PublicActivityDetailSnapshot publicActivityDetailSnapshot;

    public ActivityServiceImpl(
            ActivityMapper activityMapper,
            ActivityCategoryMapper activityCategoryMapper,
            VenueMapper venueMapper,
            ActivitySessionMapper activitySessionMapper,
            ReservationOrderMapper reservationOrderMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            Clock clock,
            ActivityChangeService activityChangeService,
            PublicActivityDetailCache publicActivityDetailCache,
            PublicActivityDetailSnapshot publicActivityDetailSnapshot
    ) {
        this.activityMapper = activityMapper;
        this.activityCategoryMapper = activityCategoryMapper;
        this.venueMapper = venueMapper;
        this.activitySessionMapper = activitySessionMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.clock = clock;
        this.activityChangeService = activityChangeService;
        this.publicActivityDetailCache = publicActivityDetailCache;
        this.publicActivityDetailSnapshot = publicActivityDetailSnapshot;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public PageResponse<PublicActivityListItemResponse> listPublishedActivities(
            PublicActivityQuery query) {
        if (query.beginDate() != null
                && query.endDate() != null
                && query.beginDate().isAfter(query.endDate())) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "开始日期不能晚于结束日期"
            );
        }

        PublicActivitySearchCriteria criteria = buildPublicSearchCriteria(query);
        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        long total = activityMapper.countPublishedForPublic(criteria, now);

        if (total == 0) {
            return PageResponse.of(
                    0,
                    criteria.pageNum(),
                    criteria.pageSize(),
                    List.of()
            );
        }

        List<PublicActivityListItemResponse> records = activityMapper
                .selectPublishedPageForPublic(criteria, criteria.offset(), now)
                .stream()
                .map(this::toPublicListItemResponse)
                .toList();

        return PageResponse.of(
                total,
                criteria.pageNum(),
                criteria.pageSize(),
                records
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public PublicActivityDetailResponse getPublishedActivityDetail(Long id) {
        return publicActivityDetailSnapshot.getOrLoad(id, () -> loadPublishedActivityDetail(id));
    }

    private PublicActivityDetailResponse loadPublishedActivityDetail(Long id) {
        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        List<PublicActivityLiveRow> live = activityMapper.selectPublishedLiveById(id, now);

        if (live.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动不存在或尚未发布");
        }

        PublicActivityDetailRow activity = publicActivityDetailCache.getOrLoad(
                id,
                live.getFirst().detailVersion(),
                () -> activityMapper.selectPublishedDetailById(id)
        );

        if (activity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动不存在或尚未发布");
        }

        List<PublicActivitySessionResponse> sessions = live.stream()
                .filter(row -> row.sessionId() != null)
                .map(this::toPublicSessionResponse)
                .toList();

        return toPublicDetailResponse(
                activity,
                sessions
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public PageResponse<AdminActivityListItemResponse> listActivitiesForAdmin(
            AdminActivityQuery query) {
        AdminActivityQuery normalizedQuery = query.withKeyword(
                TextNormalizer.trimToNull(query.keyword())
        );

        long total = activityMapper.countForAdmin(normalizedQuery);
        if (total == 0) {
            return PageResponse.of(
                    0,
                    normalizedQuery.pageNum(),
                    normalizedQuery.pageSize(),
                    List.of()
            );
        }

        List<AdminActivityListItemResponse> records = activityMapper
                .selectPageForAdmin(
                normalizedQuery,
                normalizedQuery.offset()
        )
                .stream()
                .map(this::toListItemResponse)
                .toList();

        return PageResponse.of(
                total,
                normalizedQuery.pageNum(),
                normalizedQuery.pageSize(),
                records
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AdminActivityResponse createDraft(
            Long creatorId,
            CreateActivityRequest request
    ) {

        // 防御性检查创建者ID格式，不承担JWT验签或管理员角色授权
        if (creatorId == null || creatorId <= 0) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "请先登录"
            );
        }

        // 校验分类存在且处于启用状态
        ActivityCategory category = activityCategoryMapper.selectById(request.categoryId());

        if (category == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动分类不存在"
            );
        }
        if (category.getStatus() != ActivityCategoryStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动分类已停用，不能用于创建活动"
            );
        }

        // 校验场馆存在且处于启用状态
        Venue venue = venueMapper.selectById(request.venueId());

        if (venue == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "场馆不存在"
            );
        }
        if (venue.getStatus() != VenueStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场馆已停用，不能用于创建活动"
            );
        }

        // 构造草稿活动实体
        Activity activity = buildDraftActivity(
                creatorId,
                request
        );

        // 保存活动
        int insertedRows = activityMapper.insert(activity);

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动创建失败"
            );
        }

        // 转换并返回管理端响应
        return toResponse(activity);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AdminActivityResponse getActivityForAdmin(Long id) {
        return toResponse(requireActivity(id));
    }

    @Override
    public AdminActivityResponse getActivityForOwner(Long id, Long ownerId) {
        Activity activity = requireActivity(id);
        assertOwner(activity, ownerId);
        return toResponse(activity);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteDraft(Long id) {
        deleteDraftInternal(id, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteDraftForOwner(Long id, Long ownerId) {
        deleteDraftInternal(id, ownerId);
    }

    private void deleteDraftInternal(Long id, Long requiredCreatorId) {
        Activity activity = requireActivityForUpdate(id);
        assertOwner(activity, requiredCreatorId);
        if (activity.getStatus() != ActivityStatus.DRAFT) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "只有草稿活动可以删除"
            );
        }

        long reservationCount = reservationOrderMapper.countByActivityId(id);
        if (reservationCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "草稿活动存在预约记录，数据异常，不能删除"
            );
        }

        long waitlistCount = waitlistEntryMapper.countByActivityId(id);
        if (waitlistCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "草稿活动存在候补记录，数据异常，不能删除"
            );
        }

        activitySessionMapper.deleteByActivityId(id);
        int deletedRows = activityMapper.deleteDraftById(id);
        if (deletedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "草稿活动删除失败"
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse updateActivity(
            Long id,
            UpdateActivityRequest request
    ) {
        // 兼容内部既有调用，但重要变更没有操作人时会整体回滚，不允许静默漏通知
        return updateActivity(
                id,
                request,
                null
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse updateActivity(
            Long id,
            UpdateActivityRequest request,
            Long operatorId
    ) {
        return updateActivityInternal(id, request, operatorId, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse updateActivityForOwner(
            Long id,
            UpdateActivityRequest request,
            Long ownerId
    ) {
        return updateActivityInternal(id, request, ownerId, ownerId);
    }

    private AdminActivityResponse updateActivityInternal(
            Long id,
            UpdateActivityRequest request,
            Long operatorId,
            Long requiredCreatorId
    ) {
        // 场馆共享锁在活动锁之前取得，避免反向等待
        Venue targetVenue = null;

        if (request.venueId() != null) {
            targetVenue = venueMapper.selectByIdForShare(request.venueId());

            if (targetVenue == null) {
                throw new BusinessException(
                        ErrorCode.NOT_FOUND,
                        "场馆不存在"
                );
            }
        }

        Activity activity = activityMapper.selectByIdForUpdate(id);

        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动不存在"
            );
        }
        assertOwner(activity, requiredCreatorId);
        activitySessionMapper.requireHotSessionsPaused(id);

        validateActivityUpdate(
                activity,
                request
        );

        boolean published = activity.getStatus() == ActivityStatus.PUBLISHED;
        // 活动状态已发布，场馆是否要更换
        boolean relocating = published && request.venueId() != null
                && !Objects.equals(
                        request.venueId(),
                        activity.getVenueId()
                );

        // 要更换场馆，但新场馆没有启用
        if (relocating && targetVenue.getStatus() != VenueStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "新场馆已停用"
            );
        }

        // 场次新位置映射只允许随已发布活动换场馆一起提交
        if (request.sessionLocations() != null && !relocating) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次位置映射仅用于已发布活动换场馆"
            );
        }

        // 草稿中的活动
        if (activity.getStatus() == ActivityStatus.DRAFT) {
            validateUpdatedReferences(request);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        // 记录需要通知的重要变更项
        List<String> fields = new ArrayList<>();

        // 活动已发布，需要修改标题
        if (published && request.title() != null
                && !Objects.equals(
                        activity.getTitle(),
                        normalizeRequiredUpdate(
                                request.title(),
                                "活动标题不能为空"
                        )
                )) {
            fields.add("TITLE");
        }


        // 只在重要变更需要快照或换馆校验时读取场次，简介和封面修改不扫描全列表
        List<ActivitySession> sessions = published && (!fields.isEmpty() || relocating)
                ? activitySessionMapper.selectAllByActivityId(id)
                : List.of();

        // 活动已发布，需要修改场馆和具体地址
        if (relocating) {
            validateRelocation(
                    sessions,
                    request,
                    now
            );
            fields.add("VENUE");

            if (sessions.stream()
                    .filter(s -> s.getStatus() == ActivitySessionStatus.SCHEDULED)
                    .anyMatch(s -> !Objects.equals(
                            s.getLocationDetail(),
                            TextNormalizer.trimToNull(request.sessionLocations().get(s.getId()))
                    ))) {
                fields.add("LOCATION_DETAIL");
            }
        }

        boolean importantChange = !fields.isEmpty();
        // 有重要变更时，保存原安排
        ActivityChangeSnapshot before = importantChange
                ? activityChangeService.snapshot(
                        activity,
                        sessions
                )
                : null;
        // 有重要变更时，保存需要通知的接收人
        List<Long> recipients = importantChange
                ? activityChangeService.recipients(
                        id,
                        null,
                        now
                )
                : List.of();

        // 更改为新的信息，判断是否需要写入数据库
        List<Object> previous = Arrays.asList(
                activity.getCategoryId(),
                activity.getVenueId(),
                activity.getTitle(),
                activity.getSummary(),
                activity.getDescription(),
                activity.getCoverUrl()
        );

        // 变更对象的内容，不是数据库
        applyActivityUpdate(
                activity,
                request
        );

        List<Object> current = Arrays.asList(
                activity.getCategoryId(),
                activity.getVenueId(),
                activity.getTitle(),
                activity.getSummary(),
                activity.getDescription(),
                activity.getCoverUrl()
        );

        if (previous.equals(current)) {
            return toResponse(activity);
        }

        activity.setUpdatedAt(now);

        // 条件更新在写入时再次检查状态，不能把读取时的旧状态写回数据库
        int updatedRows = activityMapper.updateEditableFields(
                activity,
                request
        );

        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动状态已变化，请刷新后重试"
            );
        }

        // 修改场馆信息
        if (relocating) {
            for (ActivitySession session : sessions) {
                if (session.getStatus() != ActivitySessionStatus.SCHEDULED) {
                    continue;
                }

                String location = TextNormalizer.trimToNull(request.sessionLocations().get(session.getId()));

                if (Objects.equals(
                        session.getLocationDetail(),
                        location
                )) {
                    continue;
                }

                if (activitySessionMapper.updateLocationForRelocation(
                        id,
                        session.getId(),
                        location,
                        now
                ) != 1) {
                    throw new BusinessException(
                            ErrorCode.CONFLICT,
                            "场次状态已变化，换场馆失败"
                    );
                }

                session.setLocationDetail(location);
            }
        }

        if (published) {
            publicActivityDetailSnapshot.evictAfterCommit(id);
        }

        // 加入重要变更的通知事件
        if (importantChange) {
            activityChangeService.record(
                    id,
                    null,
                    operatorId,
                    request.reason(),
                    fields,
                    before,
                    activityChangeService.snapshot(
                            activity,
                            sessions
                    ),
                    recipients
            );
        }

        return toResponse(activity);
    }

    /**
     * 换馆时每个正常场次都必须明确确认新位置，包括明确填写为空
     */
    private void validateRelocation(
            List<ActivitySession> sessions,
            UpdateActivityRequest request,
            LocalDateTime now
    ) {
        for (ActivitySession session : sessions) {
            if (session.getStatus() == ActivitySessionStatus.CANCELLING
                    || (session.getStatus() != ActivitySessionStatus.CANCELLED
                    && !session.getStartTime().isAfter(now))) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "存在已开始或正在取消的场次，不能整体换场馆"
                );
            }
        }

        Set<Long> requiredIds = sessions.stream()
                .filter(s -> s.getStatus() == ActivitySessionStatus.SCHEDULED)
                .map(ActivitySession::getId)
                .collect(Collectors.toSet());

        if (request.sessionLocations() == null || !request.sessionLocations().keySet().equals(requiredIds)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "换场馆必须确认每个正常场次的位置，不能遗漏或多传场次"
            );
        }

        if (request.sessionLocations().values().stream().anyMatch(v -> v != null && v.length() > 255)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "场次位置不能超过255个字符"
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse publishActivity(Long id) {
        return publishActivityInternal(id, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse publishActivityForOwner(Long id, Long ownerId) {
        return publishActivityInternal(id, ownerId);
    }

    private AdminActivityResponse publishActivityInternal(Long id, Long requiredCreatorId) {
        // 这里用于定位场馆；READ_COMMITTED避免它固定后续资格检查的旧快照
        Activity hint = requireActivity(id);
        assertOwner(hint, requiredCreatorId);

        validateDraftStatus(hint);

        Venue lockedVenue = venueMapper.selectByIdForShare(hint.getVenueId());

        if (lockedVenue == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "场馆不存在"
            );
        }

        // 排他锁阻止场次增删及修改；不能把初读 hint 当成正式发布依据
        Activity activity = requireActivityForUpdate(id);
        assertOwner(activity, requiredCreatorId);

        if (!Objects.equals(
                activity.getVenueId(),
                hint.getVenueId()
        )) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动场馆已变化，请刷新后重新发布"
            );
        }

        validateDraftStatus(activity);

        validatePublishableReferences(activity);

        LocalDateTime now = LocalDateTime.now(clock);
        long publishableSessionCount = activitySessionMapper
                .countPublishableByActivityId(
                id,
                now
        );

        if (publishableSessionCount == 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动至少需要一个可预约的未来场次才能发布"
            );
        }

        activity.setStatus(ActivityStatus.PUBLISHED);
        activity.setPublishedAt(now);
        activity.setUpdatedAt(now);

        int updatedRows = activityMapper.publishDraft(
                id,
                now
        );

        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动状态已变化，请刷新后重试"
            );
        }

        return toResponse(activity);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse cancelActivity(Long id) {
        return cancelActivityInternal(id, null);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminActivityResponse cancelActivityForOwner(Long id, Long ownerId) {
        return cancelActivityInternal(id, ownerId);
    }

    private AdminActivityResponse cancelActivityInternal(Long id, Long requiredCreatorId) {
        // 排他锁与所有单场次、参与资格操作互斥，不需要预锁全部场次
        Activity activity = requireActivityForUpdate(id);
        assertOwner(activity, requiredCreatorId);
        validateCancellableActivity(activity);
        activitySessionMapper.requireHotSessionsPaused(id);

        LocalDateTime now = LocalDateTime.now(clock);
        long futureSessionCount = activitySessionMapper
                .countFutureScheduledByActivityId(
                id,
                now
        );

        if (futureSessionCount == 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动没有可以取消的未来场次"
            );
        }

        long confirmedCount = reservationOrderMapper
                .countConfirmedForFutureScheduledSessions(
                id,
                now
        );

        if (confirmedCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动的未来场次已有用户预约，暂时不能直接取消"
            );
        }

        long waitingCount = waitlistEntryMapper
                .countWaitingForFutureScheduledSessions(
                id,
                now
        );

        if (waitingCount > 0) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动的未来场次仍有用户候补，暂时不能直接取消"
            );
        }

        activity.setStatus(ActivityStatus.CANCELLED);
        activity.setUpdatedAt(now);

        int updatedActivityRows = activityMapper.cancelPublished(
                id,
                now
        );

        if (updatedActivityRows != 1) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动状态已变化，请刷新后重试"
            );
        }

        int cancelledSessionRows = activitySessionMapper
                .cancelFutureScheduledByActivityId(
                id,
                now,
                now
        );

        if (cancelledSessionRows != futureSessionCount) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动场次批量取消失败"
            );
        }

        publicActivityDetailSnapshot.evictAfterCommit(id);
        return toResponse(activity);
    }

    /**
     * 构造一个新的草稿活动实体
     *
     * @param creatorId 创建者ID
     * @param request   创建活动请求
     * @return 草稿活动实体
     */
    private Activity buildDraftActivity(
            Long creatorId,
            CreateActivityRequest request
    ) {

        LocalDateTime now = LocalDateTime.now(clock);
        Activity activity = new Activity();

        activity.setCategoryId(request.categoryId());
        activity.setVenueId(request.venueId());
        activity.setCreatorId(creatorId);
        activity.setTitle(request.title().trim());
        activity.setSummary(request.summary().trim());
        activity.setDescription(request.description().trim());
        activity.setCoverUrl(
                TextNormalizer.trimToNull(request.coverUrl())
        );
        activity.setStatus(ActivityStatus.DRAFT);
        activity.setCreatedAt(now);
        activity.setUpdatedAt(now);

        return activity;
    }

    /**
     * 查询活动，不存在时抛出统一业务异常
     *
     * @param id 活动ID
     * @return 活动实体
     */
    private Activity requireActivity(Long id) {
        Activity activity = activityMapper.selectById(id);

        if (activity == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动不存在"
            );
        }

        return activity;
    }

    /** 取得活动级写操作的排他锁，必须在任何场次锁之前调用 */
    private Activity requireActivityForUpdate(Long id) {
        Activity activity = activityMapper.selectByIdForUpdate(id);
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
     * 校验活动是否允许取消
     *
     * @param activity 活动实体
     */
    private void validateCancellableActivity(Activity activity) {
        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动已经取消"
            );
        }
        if (activity.getStatus() != ActivityStatus.PUBLISHED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "只有已发布活动可以取消"
            );
        }
    }

    /**
     * 校验活动是否为可以发布的草稿状态
     *
     * @param activity 活动实体
     */
    private void validateDraftStatus(Activity activity) {

        if (activity.getStatus() == ActivityStatus.PUBLISHED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动已经发布"
            );
        }

        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已取消的活动不能重新发布"
            );
        }
    }

    /**
     * 校验活动关联的分类和场馆是否仍然可用
     *
     * @param activity 活动实体
     */
    private void validatePublishableReferences(Activity activity) {

        ActivityCategory category = activityCategoryMapper
                .selectById(activity.getCategoryId());

        if (category == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动分类不存在"
            );
        }

        if (category.getStatus() != ActivityCategoryStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动分类已停用，不能发布活动"
            );
        }

        Venue venue = venueMapper.selectById(activity.getVenueId());

        if (venue == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "场馆不存在"
            );
        }

        if (venue.getStatus() != VenueStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场馆已停用，不能发布活动"
            );
        }
    }

    /**
     * 校验活动状态和本次局部修改字段
     *
     * @param activity 活动实体
     * @param request  局部修改请求
     */
    private void validateActivityUpdate(
            Activity activity,
            UpdateActivityRequest request
    ) {
        boolean noFieldProvided = request.categoryId() == null
                && request.venueId() == null
                && request.title() == null
                && request.summary() == null
                && request.description() == null
                && request.coverUrl() == null;

        if (noFieldProvided) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "至少需要提供一个要修改的字段"
            );
        }


        if (activity.getStatus() == ActivityStatus.CANCELLED) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已取消的活动不能修改"
            );
        }

        if (activity.getStatus() == ActivityStatus.PUBLISHED
                && request.categoryId() != null) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "已发布活动暂不支持修改分类"
            );
        }
    }

    /**
     * 校验草稿准备修改的新分类和新场馆
     *
     * @param request 局部修改请求
     */
    private void validateUpdatedReferences(UpdateActivityRequest request) {
        if (request.categoryId() != null) {
            ActivityCategory category = activityCategoryMapper
                    .selectById(request.categoryId());

            if (category == null) {
                throw new BusinessException(
                        ErrorCode.NOT_FOUND,
                        "活动分类不存在"
                );
            }

            if (category.getStatus() != ActivityCategoryStatus.ENABLED) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "活动分类已停用，不能用于修改活动"
                );
            }
        }

        if (request.venueId() != null) {
            Venue newVenue = venueMapper.selectById(request.venueId());

            if (newVenue == null) {
                throw new BusinessException(
                        ErrorCode.NOT_FOUND,
                        "场馆不存在"
                );
            }

            if (newVenue.getStatus() != VenueStatus.ENABLED) {
                throw new BusinessException(
                        ErrorCode.CONFLICT,
                        "场馆已停用，不能用于修改活动"
                );
            }
        }
    }

    /**
     * 将局部修改请求应用到活动实体
     *
     * @param activity 活动实体
     * @param request  局部修改请求
     */
    private void applyActivityUpdate(
            Activity activity,
            UpdateActivityRequest request
    ) {

        if (request.categoryId() != null) {
            activity.setCategoryId(request.categoryId());
        }

        if (request.venueId() != null) {
            activity.setVenueId(request.venueId());
        }

        if (request.title() != null) {
            activity.setTitle(
                    normalizeRequiredUpdate(
                            request.title(),
                            "活动标题不能为空"
                    )
            );
        }

        if (request.summary() != null) {
            activity.setSummary(
                    normalizeRequiredUpdate(
                            request.summary(),
                            "活动简介不能为空"
                    )
            );
        }

        if (request.description() != null) {
            activity.setDescription(
                    normalizeRequiredUpdate(
                            request.description(),
                            "活动详情不能为空"
                    )
            );
        }

        if (request.coverUrl() != null) {
            activity.setCoverUrl(TextNormalizer.trimToNull(request.coverUrl()));
        }
    }

    /**
     * 去除必填文本首尾空白并拒绝空内容
     *
     * @param value        待处理文本
     * @param emptyMessage 空内容提示
     * @return 规范化后的文本
     */
    private String normalizeRequiredUpdate(
            String value,
            String emptyMessage
    ) {
        String normalized = TextNormalizer.trimToNull(value);
        if (normalized == null) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    emptyMessage
            );
        }
        return normalized;
    }

    /**
     * 将活动实体转换为管理端响应
     *
     * @param activity 活动实体
     * @return 管理端活动响应
     */
    private AdminActivityResponse toResponse(Activity activity) {
        return new AdminActivityResponse(
                activity.getId(),
                activity.getCategoryId(),
                activity.getVenueId(),
                activity.getCreatorId(),
                activity.getTitle(),
                activity.getSummary(),
                activity.getDescription(),
                activity.getCoverUrl(),
                activity.getStatus(),
                activity.getPublishedAt(),
                activity.getCreatedAt(),
                activity.getUpdatedAt()
        );
    }

    /**
     * 将数据库列表行转换为管理端列表响应
     *
     * @param row 数据库列表行
     * @return 管理端活动列表响应
     */
    private AdminActivityListItemResponse toListItemResponse(AdminActivityListRow row) {
        return new AdminActivityListItemResponse(
                row.getId(),
                row.getCategoryId(),
                row.getCategoryName(),
                row.getVenueId(),
                row.getVenueName(),
                row.getCreatorId(),
                row.getTitle(),
                row.getSummary(),
                row.getCoverUrl(),
                row.getStatus(),
                row.getPublishedAt(),
                row.getCreatedAt(),
                row.getUpdatedAt()
        );
    }

    /**
     * 将公开查询参数转换为数据访问层条件
     *
     * @param query 公开查询参数
     * @return 数据访问层查询条件
     */
    private PublicActivitySearchCriteria buildPublicSearchCriteria(
            PublicActivityQuery query) {
        LocalDateTime beginTime = query.beginDate() == null
                ? null
                : query.beginDate().atStartOfDay();
        LocalDateTime endTimeExclusive = query.endDate() == null
                ? null
                : query.endDate().plusDays(1).atStartOfDay();

        return new PublicActivitySearchCriteria(
                TextNormalizer.trimToNull(query.keyword()),
                query.categoryId(),
                TextNormalizer.trimToNull(query.city()),
                TextNormalizer.trimToNull(query.district()),
                beginTime,
                endTimeExclusive,
                query.pageNum(),
                query.pageSize(),
                Boolean.TRUE.equals(query.hotOnly()),
                query.sort()
        );
    }

    /**
     * 将数据库列表行转换为普通用户活动列表响应
     *
     * @param row 数据库列表行
     * @return 普通用户活动列表响应
     */
    private PublicActivityListItemResponse toPublicListItemResponse(
            PublicActivityListRow row) {
        return new PublicActivityListItemResponse(
                row.getId(),
                row.getTitle(),
                row.getSummary(),
                row.getCoverUrl(),
                row.getCategoryId(),
                row.getCategoryName(),
                row.getVenueId(),
                row.getVenueName(),
                row.getCity(),
                row.getDistrict(),
                row.getAddress(),
                row.getNextSessionStartTime(),
                row.isHasHotSession()
        );
    }

    /**
     * 将数据库详情行和公开场次组装为活动详情响应
     *
     * @param row      活动详情查询结果
     * @param sessions 公开场次列表
     * @return 普通用户活动详情响应
     */
    private PublicActivityDetailResponse toPublicDetailResponse(
            PublicActivityDetailRow row,
            List<PublicActivitySessionResponse> sessions
    ) {
        return new PublicActivityDetailResponse(
                row.getId(),
                row.getTitle(),
                row.getSummary(),
                row.getDescription(),
                row.getCoverUrl(),
                row.getCategoryId(),
                row.getCategoryName(),
                row.getCategoryIconUrl(),
                row.getVenueId(),
                row.getVenueName(),
                row.getCity(),
                row.getDistrict(),
                row.getAddress(),
                row.getVenueDescription(),
                row.getContactPhone(),
                row.getPublishedAt(),
                sessions
        );
    }

    /**
     * 将实时场次查询结果转换为普通用户场次响应
     *
     * @param session 实时场次查询结果
     * @return 普通用户场次响应
     */
    private PublicActivitySessionResponse toPublicSessionResponse(
            PublicActivityLiveRow session) {
        return new PublicActivitySessionResponse(
                session.sessionId(),
                session.startTime(),
                session.endTime(),
                session.bookingStartTime(),
                session.bookingEndTime(),
                session.locationDetail(),
                session.capacity(),
                session.remainingCapacity(),
                session.hotMode(),
                session.hotPaused()
        );
    }

}
