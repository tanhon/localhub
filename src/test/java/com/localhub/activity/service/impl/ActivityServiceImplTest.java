package com.localhub.activity.service.impl;

import com.localhub.activity.service.PublicActivityDetailCache;
import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activitychange.service.ActivityChangeService;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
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
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.category.domain.ActivityCategory;
import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("活动业务")
class ActivityServiceImplTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-08-31T08:00:00.123456Z"),
            ZoneOffset.UTC
    );

    private static final LocalDateTime FIXED_NOW =
            LocalDateTime.now(FIXED_CLOCK);
    private static final LocalDateTime FIXED_NOW_MILLIS = FIXED_NOW.truncatedTo(ChronoUnit.MILLIS);

    @Mock
    private ActivityMapper activityMapper;

    @Mock
    private ActivityCategoryMapper activityCategoryMapper;

    @Mock
    private VenueMapper venueMapper;

    @Mock
    private ActivitySessionMapper activitySessionMapper;

    @Mock
    private ReservationOrderMapper reservationOrderMapper;

    @Mock
    private WaitlistEntryMapper waitlistEntryMapper;
    @Mock
    private PublicActivityDetailCache publicActivityDetailCache;
    @Mock
    private PublicActivityDetailSnapshot publicActivityDetailSnapshot;

    private ActivityServiceImpl activityService;

    @BeforeEach
    void setUp() {
        Mockito.lenient().when(activityMapper.selectByIdForUpdate(ArgumentMatchers.anyLong()))
                .thenAnswer(call -> activityMapper.selectById((Long) call.getArgument(0)));
        Mockito.lenient().when(venueMapper.selectByIdForShare(ArgumentMatchers.anyLong()))
                .thenAnswer(call -> venueMapper.selectById((Long) call.getArgument(0)));
        Mockito.lenient().when(publicActivityDetailCache.getOrLoad(
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyString(), ArgumentMatchers.any()))
                .thenAnswer(call -> call.<Supplier<PublicActivityDetailRow>>getArgument(2).get());
        Mockito.lenient().when(publicActivityDetailSnapshot.getOrLoad(ArgumentMatchers.anyLong(), ArgumentMatchers.any()))
                .thenAnswer(call -> call.<Supplier<PublicActivityDetailResponse>>getArgument(1).get());
        activityService = new ActivityServiceImpl(
                activityMapper,
                activityCategoryMapper,
                venueMapper,
                activitySessionMapper,
                reservationOrderMapper,
                waitlistEntryMapper,
                FIXED_CLOCK,
                Mockito.mock(ActivityChangeService.class),
                publicActivityDetailCache,
                publicActivityDetailSnapshot
        );
    }

    @Test
    @DisplayName("普通用户可以按条件分页查询已发布活动")
    void listPublishedActivities_shouldNormalizeConditionsAndReturnPage() {
        PublicActivityQuery query = new PublicActivityQuery(
                "  音乐  ",
                1L,
                "  成都  ",
                "  锦江区  ",
                LocalDate.of(
                        2026,
                        9,
                        1
                ),
                LocalDate.of(
                        2026,
                        9,
                        3
                ),
                2,
                12
        );
        when(activityMapper.countPublishedForPublic(
                any(PublicActivitySearchCriteria.class), eq(FIXED_NOW_MILLIS)
        )).thenReturn(25L);
        when(activityMapper.selectPublishedPageForPublic(
                any(PublicActivitySearchCriteria.class), eq(12L), eq(FIXED_NOW_MILLIS)
        )).thenReturn(List.of(publicActivityListRow()));

        PageResponse<PublicActivityListItemResponse> response =
                activityService.listPublishedActivities(query);

        ArgumentCaptor<PublicActivitySearchCriteria> criteriaCaptor =
                ArgumentCaptor.forClass(PublicActivitySearchCriteria.class);
        verify(activityMapper).countPublishedForPublic(criteriaCaptor.capture(), eq(FIXED_NOW_MILLIS));
        PublicActivitySearchCriteria criteria = criteriaCaptor.getValue();
        verify(activityMapper).selectPublishedPageForPublic(criteria, 12L, FIXED_NOW_MILLIS);

        assertAll(
                "检查公开查询条件",
                () -> assertEquals(
                        "音乐",
                        criteria.keyword()
                ),
                () -> assertEquals(
                        1L,
                        criteria.categoryId()
                ),
                () -> assertEquals(
                        "成都",
                        criteria.city()
                ),
                () -> assertEquals(
                        "锦江区",
                        criteria.district()
                ),
                () -> assertEquals(
                        LocalDateTime.of(
                                2026,
                                9,
                                1,
                                0,
                                0
                        ),
                        criteria.beginTime()
                ),
                () -> assertEquals(
                        LocalDateTime.of(
                                2026,
                                9,
                                4,
                                0,
                                0
                        ),
                        criteria.endTimeExclusive()
                ),
                () -> assertEquals(
                        12L,
                        criteria.offset()
                )
        );
        assertAll(
                "检查公开活动分页结果",
                () -> assertEquals(
                        25L,
                        response.total()
                ),
                () -> assertEquals(
                        3L,
                        response.totalPages()
                ),
                () -> assertEquals(
                        2,
                        response.pageNum()
                ),
                () -> assertEquals(
                        12,
                        response.pageSize()
                ),
                () -> assertEquals(
                        1,
                        response.records().size()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        response.records().getFirst().title()
                ),
                () -> assertEquals(
                        "音乐",
                        response.records().getFirst().categoryName()
                ),
                () -> assertEquals(
                        "锦江青年剧场",
                        response.records().getFirst().venueName()
                ),
                () -> assertEquals(
                        LocalDateTime.of(
                                2026,
                                9,
                                2,
                                19,
                                30
                        ),
                        response.records().getFirst().nextSessionStartTime()
                )
        );
    }

    @Test
    @DisplayName("没有符合条件的公开活动时不查询分页明细")
    void listPublishedActivities_shouldReturnEmptyPage_whenNoActivityMatches() {
        PublicActivityQuery query = new PublicActivityQuery(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
        when(activityMapper.countPublishedForPublic(
                any(PublicActivitySearchCriteria.class), eq(FIXED_NOW_MILLIS)
        )).thenReturn(0L);

        PageResponse<PublicActivityListItemResponse> response =
                activityService.listPublishedActivities(query);

        assertAll(
                () -> assertEquals(
                        0L,
                        response.total()
                ),
                () -> assertEquals(
                        0L,
                        response.totalPages()
                ),
                () -> assertEquals(
                        1,
                        response.pageNum()
                ),
                () -> assertEquals(
                        12,
                        response.pageSize()
                ),
                () -> assertEquals(
                        List.of(),
                        response.records()
                )
        );
        verify(
                activityMapper,
                never()
        ).selectPublishedPageForPublic(
                any(PublicActivitySearchCriteria.class),
                anyLong(),
                any()
        );
    }

    @Test
    @DisplayName("开始日期晚于结束日期时拒绝查询")
    void listPublishedActivities_shouldThrowBadRequest_whenDateRangeIsInvalid() {
        PublicActivityQuery query = new PublicActivityQuery(
                null,
                null,
                null,
                null,
                LocalDate.of(
                        2026,
                        9,
                        4
                ),
                LocalDate.of(
                        2026,
                        9,
                        3
                ),
                1,
                12
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.listPublishedActivities(query)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "开始日期不能晚于结束日期",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(activityMapper);
    }

    @Test
    @DisplayName("普通用户可以查看已发布活动及其公开场次")
    void getPublishedActivityDetail_shouldReturnCombinedDetail_whenPublished() {
        PublicActivityDetailRow row = publicActivityDetailRow();
        ActivitySession session = publicActivitySession();
        when(activityMapper.selectPublishedDetailById(100L)).thenReturn(row);
        when(activityMapper.selectPublishedLiveById(100L, FIXED_NOW_MILLIS)).thenReturn(List.of(new PublicActivityLiveRow(
                "version", session.getId(), session.getStartTime(), session.getEndTime(),
                session.getBookingStartTime(), session.getBookingEndTime(), session.getLocationDetail(),
                session.getCapacity(), session.getRemainingCapacity(), true, false)));

        PublicActivityDetailResponse response =
                activityService.getPublishedActivityDetail(100L);

        assertAll(
                "检查活动、分类和场馆信息",
                () -> assertEquals(
                        100L,
                        response.id()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        response.title()
                ),
                () -> assertEquals(
                        "这里是活动详细介绍",
                        response.description()
                ),
                () -> assertEquals(
                        "音乐",
                        response.categoryName()
                ),
                () -> assertEquals(
                        "/icons/music.svg",
                        response.categoryIconUrl()
                ),
                () -> assertEquals(
                        "锦江青年剧场",
                        response.venueName()
                ),
                () -> assertEquals(
                        "成都",
                        response.city()
                ),
                () -> assertEquals(
                        "场馆东门旁",
                        response.venueDescription()
                ),
                () -> assertEquals(
                        "028-12345678",
                        response.contactPhone()
                )
        );
        assertAll(
                "检查公开场次信息",
                () -> assertEquals(
                        1,
                        response.sessions().size()
                ),
                () -> assertEquals(
                        1000L,
                        response.sessions().getFirst().id()
                ),
                () -> assertEquals(
                        LocalDateTime.of(
                                2026,
                                9,
                                2,
                                19,
                                30
                        ),
                        response.sessions().getFirst().startTime()
                ),
                () -> assertEquals(
                        "二层A厅",
                        response.sessions().getFirst().locationDetail()
                ),
                () -> assertEquals(
                        200,
                        response.sessions().getFirst().capacity()
                ),
                () -> assertEquals(
                        80,
                        response.sessions().getFirst().remainingCapacity()
                ),
                () -> assertEquals(true, response.sessions().getFirst().hotMode()),
                () -> assertEquals(false, response.sessions().getFirst().hotPaused())
        );
        verify(activityMapper).selectPublishedDetailById(100L);
        verify(activityMapper).selectPublishedLiveById(100L, FIXED_NOW_MILLIS);
    }

    @Test
    @DisplayName("已发布活动没有公开场次时返回空场次列表")
    void getPublishedActivityDetail_shouldReturnEmptySessions_whenNoFutureSessionExists() {
        when(activityMapper.selectPublishedDetailById(100L))
                .thenReturn(publicActivityDetailRow());
        when(activityMapper.selectPublishedLiveById(100L, FIXED_NOW_MILLIS)).thenReturn(List.of(
                new PublicActivityLiveRow("version", null, null, null, null, null, null, null, null, false, false)));

        PublicActivityDetailResponse response =
                activityService.getPublishedActivityDetail(100L);

        assertEquals(
                List.of(),
                response.sessions()
        );
    }

    @Test
    @DisplayName("活动不存在或未发布时普通用户不能查看详情")
    void getPublishedActivityDetail_shouldThrowNotFound_whenActivityIsNotPublic() {
        when(activityMapper.selectPublishedLiveById(100L, FIXED_NOW_MILLIS)).thenReturn(List.of());

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.getPublishedActivityDetail(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动不存在或尚未发布",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("管理端条件分页查询活动")
    void listActivitiesForAdmin_shouldNormalizeKeywordAndReturnPage() {
        AdminActivityQuery query = new AdminActivityQuery(
                "  音乐  ",
                ActivityStatus.DRAFT,
                1L,
                2L,
                10L,
                2,
                10
        );
        AdminActivityListRow row = activityListRow();
        when(activityMapper.countForAdmin(any(AdminActivityQuery.class))).thenReturn(21L);
        when(activityMapper.selectPageForAdmin(
                any(AdminActivityQuery.class),
                eq(10L)
        ))
                .thenReturn(List.of(row));

        PageResponse<AdminActivityListItemResponse> response =
                activityService.listActivitiesForAdmin(query);

        ArgumentCaptor<AdminActivityQuery> queryCaptor =
                ArgumentCaptor.forClass(AdminActivityQuery.class);
        verify(activityMapper).countForAdmin(queryCaptor.capture());
        AdminActivityQuery normalizedQuery = queryCaptor.getValue();

        assertAll(
                "检查查询条件和分页结果",
                () -> assertEquals(
                        "音乐",
                        normalizedQuery.keyword()
                ),
                () -> assertEquals(
                        21L,
                        response.total()
                ),
                () -> assertEquals(
                        3L,
                        response.totalPages()
                ),
                () -> assertEquals(
                        2,
                        response.pageNum()
                ),
                () -> assertEquals(
                        10,
                        response.pageSize()
                ),
                () -> assertEquals(
                        1,
                        response.records().size()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        response.records().getFirst().title()
                ),
                () -> assertEquals(
                        "音乐",
                        response.records().getFirst().categoryName()
                ),
                () -> assertEquals(
                        "城市文化中心",
                        response.records().getFirst().venueName()
                )
        );
        verify(activityMapper).selectPageForAdmin(
                any(AdminActivityQuery.class),
                eq(10L)
        );
    }

    @Test
    @DisplayName("没有符合条件的活动时不执行分页明细查询")
    void listActivitiesForAdmin_shouldReturnEmptyPage_whenNoActivityMatches() {
        AdminActivityQuery query = new AdminActivityQuery(
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
        when(activityMapper.countForAdmin(any(AdminActivityQuery.class))).thenReturn(0L);

        PageResponse<AdminActivityListItemResponse> response =
                activityService.listActivitiesForAdmin(query);

        assertAll(
                () -> assertEquals(
                        0L,
                        response.total()
                ),
                () -> assertEquals(
                        0L,
                        response.totalPages()
                ),
                () -> assertEquals(
                        1,
                        response.pageNum()
                ),
                () -> assertEquals(
                        20,
                        response.pageSize()
                ),
                () -> assertEquals(
                        List.of(),
                        response.records()
                )
        );
        verify(
                activityMapper,
                never()
        )
                .selectPageForAdmin(
                any(AdminActivityQuery.class),
                anyLong()
        );
    }

    @Test
    @DisplayName("分类和场馆有效时创建草稿活动")
    void createDraft_shouldInsertAndReturnDraft_whenReferencesAreValid() {
        // Arrange：准备有效请求和关联数据
        CreateActivityRequest request = validRequest();
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L))
                .thenReturn(venue(VenueStatus.ENABLED));
        when(activityMapper.insert(any(Activity.class)))
                .thenAnswer(invocation -> {
                    Activity activity = invocation.getArgument(0);
                    activity.setId(100L);
                    return 1;
                });

        // Act：创建草稿活动
        AdminActivityResponse response = activityService.createDraft(
                10L,
                request
        );

        // Assert：检查保存实体和返回结果
        ArgumentCaptor<Activity> captor = ArgumentCaptor.forClass(Activity.class);
        verify(activityMapper).insert(captor.capture());
        Activity insertedActivity = captor.getValue();

        assertAll(
                "检查写入数据库的草稿活动",
                () -> assertEquals(
                        1L,
                        insertedActivity.getCategoryId()
                ),
                () -> assertEquals(
                        2L,
                        insertedActivity.getVenueId()
                ),
                () -> assertEquals(
                        10L,
                        insertedActivity.getCreatorId()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        insertedActivity.getTitle()
                ),
                () -> assertEquals(
                        "面向年轻人的户外音乐活动",
                        insertedActivity.getSummary()
                ),
                () -> assertEquals(
                        "这里是活动详细介绍",
                        insertedActivity.getDescription()
                ),
                () -> assertEquals(
                        "/images/music.jpg",
                        insertedActivity.getCoverUrl()
                ),
                () -> assertEquals(
                        ActivityStatus.DRAFT,
                        insertedActivity.getStatus()
                ),
                () -> assertNull(insertedActivity.getPublishedAt()),
                () -> assertNotNull(insertedActivity.getCreatedAt()),
                () -> assertNotNull(insertedActivity.getUpdatedAt()),
                () -> assertEquals(
                        insertedActivity.getCreatedAt(),
                        insertedActivity.getUpdatedAt()
                )
        );

        assertAll(
                "检查返回给管理端的活动数据",
                () -> assertEquals(
                        100L,
                        response.id()
                ),
                () -> assertEquals(
                        1L,
                        response.categoryId()
                ),
                () -> assertEquals(
                        2L,
                        response.venueId()
                ),
                () -> assertEquals(
                        10L,
                        response.creatorId()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        response.title()
                ),
                () -> assertEquals(
                        ActivityStatus.DRAFT,
                        response.status()
                ),
                () -> assertNull(response.publishedAt()),
                () -> assertNotNull(response.createdAt()),
                () -> assertNotNull(response.updatedAt())
        );

        verify(activityCategoryMapper).selectById(1L);
        verify(venueMapper).selectById(2L);
    }

    @ParameterizedTest(name = "创建者ID为 {0} 时拒绝创建")
    @NullSource
    @ValueSource(longs = {0L, -1L})
    @DisplayName("创建者ID无效时返回未登录异常")
    void createDraft_shouldThrowUnauthorized_whenCreatorIdIsInvalid(Long creatorId) {
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        creatorId,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.UNAUTHORIZED,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "请先登录",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityCategoryMapper,
                venueMapper,
                activityMapper
        );
    }

    @Test
    @DisplayName("分类不存在时停止创建")
    void createDraft_shouldThrowNotFound_whenCategoryDoesNotExist() {
        when(activityCategoryMapper.selectById(1L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        10L,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动分类不存在",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                venueMapper,
                activityMapper
        );
    }

    @Test
    @DisplayName("分类已停用时停止创建")
    void createDraft_shouldThrowConflict_whenCategoryIsDisabled() {
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.DISABLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        10L,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动分类已停用，不能用于创建活动",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                venueMapper,
                activityMapper
        );
    }

    @Test
    @DisplayName("场馆不存在时停止创建")
    void createDraft_shouldThrowNotFound_whenVenueDoesNotExist() {
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        10L,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场馆不存在",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).insert(any(Activity.class));
    }

    @Test
    @DisplayName("场馆已停用时停止创建")
    void createDraft_shouldThrowConflict_whenVenueIsDisabled() {
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L))
                .thenReturn(venue(VenueStatus.DISABLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        10L,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场馆已停用，不能用于创建活动",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).insert(any(Activity.class));
    }

    @Test
    @DisplayName("数据库未写入活动时抛出服务器异常")
    void createDraft_shouldThrowInternalServerError_whenInsertAffectsNoRows() {
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L))
                .thenReturn(venue(VenueStatus.ENABLED));
        when(activityMapper.insert(any(Activity.class))).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.createDraft(
                        10L,
                        validRequest()
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动创建失败",
                        exception.getMessage()
                )
        );
        verify(activityMapper).insert(any(Activity.class));
    }

    @Test
    @DisplayName("活动存在时返回管理端活动详情")
    void getActivityForAdmin_shouldReturnResponse_whenActivityExists() {
        LocalDateTime createdAt = LocalDateTime.of(
                2026,
                8,
                30,
                10,
                0
        );
        LocalDateTime updatedAt = LocalDateTime.of(
                2026,
                8,
                30,
                11,
                0
        );
        Activity activity = new Activity();
        activity.setId(100L);
        activity.setCategoryId(1L);
        activity.setVenueId(2L);
        activity.setCreatorId(10L);
        activity.setTitle("城市夏日音乐节");
        activity.setSummary("面向年轻人的户外音乐活动");
        activity.setDescription("这里是活动详细介绍");
        activity.setCoverUrl("/images/music.jpg");
        activity.setStatus(ActivityStatus.DRAFT);
        activity.setCreatedAt(createdAt);
        activity.setUpdatedAt(updatedAt);
        when(activityMapper.selectById(100L)).thenReturn(activity);

        AdminActivityResponse response = activityService.getActivityForAdmin(100L);

        assertAll(
                () -> assertEquals(
                        100L,
                        response.id()
                ),
                () -> assertEquals(
                        1L,
                        response.categoryId()
                ),
                () -> assertEquals(
                        2L,
                        response.venueId()
                ),
                () -> assertEquals(
                        10L,
                        response.creatorId()
                ),
                () -> assertEquals(
                        "城市夏日音乐节",
                        response.title()
                ),
                () -> assertEquals(
                        "面向年轻人的户外音乐活动",
                        response.summary()
                ),
                () -> assertEquals(
                        "这里是活动详细介绍",
                        response.description()
                ),
                () -> assertEquals(
                        "/images/music.jpg",
                        response.coverUrl()
                ),
                () -> assertEquals(
                        ActivityStatus.DRAFT,
                        response.status()
                ),
                () -> assertNull(response.publishedAt()),
                () -> assertEquals(
                        createdAt,
                        response.createdAt()
                ),
                () -> assertEquals(
                        updatedAt,
                        response.updatedAt()
                )
        );
        verify(activityMapper).selectById(100L);
    }

    @Test
    @DisplayName("活动不存在时返回404业务异常")
    void getActivityForAdmin_shouldThrowNotFound_whenActivityDoesNotExist() {
        when(activityMapper.selectById(999L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.getActivityForAdmin(999L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动不存在",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectById(999L);
    }

    @Test
    @DisplayName("草稿没有预约候补时先删除场次再删除活动")
    void deleteDraft_shouldDeleteSessionsBeforeActivity_whenDraftIsSafe() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(reservationOrderMapper.countByActivityId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countByActivityId(100L)).thenReturn(0L);
        when(activitySessionMapper.deleteByActivityId(100L)).thenReturn(2);
        when(activityMapper.deleteDraftById(100L)).thenReturn(1);

        activityService.deleteDraft(100L);

        InOrder deleteOrder = inOrder(
                activityMapper,
                reservationOrderMapper,
                waitlistEntryMapper,
                activitySessionMapper
        );
        deleteOrder.verify(activityMapper).selectById(100L);
        deleteOrder.verify(reservationOrderMapper).countByActivityId(100L);
        deleteOrder.verify(waitlistEntryMapper).countByActivityId(100L);
        deleteOrder.verify(activitySessionMapper).deleteByActivityId(100L);
        deleteOrder.verify(activityMapper).deleteDraftById(100L);
    }

    @ParameterizedTest(name = "状态为 {0} 的活动不能物理删除")
    @EnumSource(value = ActivityStatus.class, names = {"PUBLISHED", "CANCELLED"})
    @DisplayName("非草稿活动不能物理删除")
    void deleteDraft_shouldThrowConflict_whenActivityIsNotDraft(
            ActivityStatus status) {
        when(activityMapper.selectById(100L)).thenReturn(activity(status));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.deleteDraft(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "只有草稿活动可以删除",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
        verify(activityMapper).selectByIdForUpdate(100L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("草稿活动存在预约记录时拒绝删除")
    void deleteDraft_shouldThrowConflict_whenReservationExists() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(reservationOrderMapper.countByActivityId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.deleteDraft(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿活动存在预约记录，数据异常，不能删除",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(waitlistEntryMapper);
        verify(
                activitySessionMapper,
                never()
        ).deleteByActivityId(100L);
        verify(
                activityMapper,
                never()
        ).deleteDraftById(100L);
    }

    @Test
    @DisplayName("草稿活动存在候补记录时拒绝删除")
    void deleteDraft_shouldThrowConflict_whenWaitlistExists() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(reservationOrderMapper.countByActivityId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countByActivityId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.deleteDraft(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿活动存在候补记录，数据异常，不能删除",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).deleteByActivityId(100L);
        verify(
                activityMapper,
                never()
        ).deleteDraftById(100L);
    }

    @Test
    @DisplayName("按草稿状态删除活动失败时抛出服务器异常")
    void deleteDraft_shouldThrowInternalServerError_whenActivityDeleteFails() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(reservationOrderMapper.countByActivityId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countByActivityId(100L)).thenReturn(0L);
        when(activitySessionMapper.deleteByActivityId(100L)).thenReturn(2);
        when(activityMapper.deleteDraftById(100L)).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.deleteDraft(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿活动删除失败",
                        exception.getMessage()
                )
        );
        verify(activitySessionMapper).deleteByActivityId(100L);
    }

    @Test
    @DisplayName("草稿活动可以局部修改全部基础信息")
    void updateActivity_shouldUpdateAllProvidedFields_whenActivityIsDraft() {
        Activity activity = activity(ActivityStatus.DRAFT);
        UpdateActivityRequest request = new UpdateActivityRequest(
                2L,
                3L,
                "  秋日城市音乐节  ",
                "  更新后的活动简介  ",
                "  更新后的活动详情  ",
                "  /images/autumn.jpg  "
        );
        when(activityMapper.selectById(100L)).thenReturn(activity);
        when(activityCategoryMapper.selectById(2L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(3L)).thenReturn(venue(VenueStatus.ENABLED));
        when(activityMapper.updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        )).thenReturn(1);

        AdminActivityResponse response =
                activityService.updateActivity(
                        100L,
                        request
                );

        ArgumentCaptor<Activity> activityCaptor =
                ArgumentCaptor.forClass(Activity.class);
        verify(activityMapper).updateEditableFields(
                activityCaptor.capture(),
                eq(request)
        );
        Activity updatedActivity = activityCaptor.getValue();
        assertAll(
                () -> assertEquals(
                        2L,
                        updatedActivity.getCategoryId()
                ),
                () -> assertEquals(
                        3L,
                        updatedActivity.getVenueId()
                ),
                () -> assertEquals(
                        "秋日城市音乐节",
                        updatedActivity.getTitle()
                ),
                () -> assertEquals(
                        "更新后的活动简介",
                        updatedActivity.getSummary()
                ),
                () -> assertEquals(
                        "更新后的活动详情",
                        updatedActivity.getDescription()
                ),
                () -> assertEquals(
                        "/images/autumn.jpg",
                        updatedActivity.getCoverUrl()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        updatedActivity.getUpdatedAt()
                ),
                () -> assertEquals(
                        "秋日城市音乐节",
                        response.title()
                )
        );
    }

    @Test
    @DisplayName("已发布活动可以修改展示信息并清除封面")
    void updateActivity_shouldUpdateDisplayFields_whenActivityIsPublished() {
        Activity activity = activity(ActivityStatus.PUBLISHED);
        UpdateActivityRequest request = new UpdateActivityRequest(
                null,
                null,
                "  夏日音乐节最新说明  ",
                null,
                null,
                "   "
        );
        when(activityMapper.selectById(100L)).thenReturn(activity);
        when(activityMapper.updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        )).thenReturn(1);

        AdminActivityResponse response =
                activityService.updateActivity(
                        100L,
                        request
                );

        assertAll(
                () -> assertEquals(
                        "夏日音乐节最新说明",
                        response.title()
                ),
                () -> assertNull(response.coverUrl()),
                () -> assertEquals(
                        1L,
                        response.categoryId()
                ),
                () -> assertEquals(
                        2L,
                        response.venueId()
                ),
                () -> assertEquals(
                        ActivityStatus.PUBLISHED,
                        response.status()
                )
        );
        verifyNoInteractions(
                activityCategoryMapper,
                venueMapper
        );
    }

    @Test
    @DisplayName("已发布活动仍不支持修改分类")
    void updateActivity_shouldThrowConflict_whenPublishedChangesKeyFields() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        UpdateActivityRequest request = new UpdateActivityRequest(
                2L,
                null,
                null,
                null,
                null,
                null
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        100L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已发布活动暂不支持修改分类",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityCategoryMapper,
                venueMapper
        );
        verify(
                activityMapper,
                never()
        ).updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        );
    }

    @Test
    @DisplayName("已取消活动不能修改")
    void updateActivity_shouldThrowConflict_whenActivityIsCancelled() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.CANCELLED));
        UpdateActivityRequest request = new UpdateActivityRequest(
                null,
                null,
                "新的标题",
                null,
                null,
                null
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        100L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已取消的活动不能修改",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        );
    }

    @Test
    @DisplayName("没有提供任何字段时拒绝修改")
    void updateActivity_shouldThrowBadRequest_whenNoFieldIsProvided() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        UpdateActivityRequest request = new UpdateActivityRequest(
                null,
                null,
                null,
                null,
                null,
                null
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        100L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "至少需要提供一个要修改的字段",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        );
    }

    @Test
    @DisplayName("草稿准备使用的分类已停用时拒绝修改")
    void updateActivity_shouldThrowConflict_whenNewCategoryIsDisabled() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(activityCategoryMapper.selectById(2L))
                .thenReturn(category(ActivityCategoryStatus.DISABLED));
        UpdateActivityRequest request = new UpdateActivityRequest(
                2L,
                null,
                null,
                null,
                null,
                null
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        100L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动分类已停用，不能用于修改活动",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(venueMapper);
        verify(
                activityMapper,
                never()
        ).updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        );
    }

    @Test
    @DisplayName("读取后状态变化导致修改失败时返回冲突")
    void updateActivity_shouldThrowConflict_whenUpdateFails() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(activityMapper.updateEditableFields(
                any(Activity.class),
                any(UpdateActivityRequest.class)
        )).thenReturn(0);
        UpdateActivityRequest request = new UpdateActivityRequest(
                null,
                null,
                "新的活动标题",
                null,
                null,
                null
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        100L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动状态已变化，请刷新后重试",
                        exception.getMessage()
                )
        );
    }

    @Test
    @DisplayName("草稿具备可预约未来场次时发布活动")
    void publishActivity_shouldPublishDraft_whenRequirementsAreMet() {
        Activity activity = activity(ActivityStatus.DRAFT);
        when(activityMapper.selectById(100L)).thenReturn(activity);
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L)).thenReturn(venue(VenueStatus.ENABLED));
        when(activitySessionMapper.countPublishableByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1L);
        when(activityMapper.publishDraft(
                100L,
                FIXED_NOW
        )).thenReturn(1);

        AdminActivityResponse response = activityService.publishActivity(100L);

        verify(activityMapper).publishDraft(
                100L,
                FIXED_NOW
        );
        Activity publishedActivity = activity;
        assertAll(
                () -> assertEquals(
                        ActivityStatus.PUBLISHED,
                        publishedActivity.getStatus()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        publishedActivity.getPublishedAt()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        publishedActivity.getUpdatedAt()
                ),
                () -> assertEquals(
                        ActivityStatus.PUBLISHED,
                        response.status()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        response.publishedAt()
                )
        );
    }

    @Test
    @DisplayName("已经发布的活动不能重复发布")
    void publishActivity_shouldThrowConflict_whenActivityIsAlreadyPublished() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动已经发布",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityCategoryMapper,
                venueMapper
        );
        verifyNoInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("已经取消的活动不能重新发布")
    void publishActivity_shouldThrowConflict_whenActivityIsCancelled() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.CANCELLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已取消的活动不能重新发布",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityCategoryMapper,
                venueMapper
        );
        verifyNoInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("活动分类已停用时不能发布活动")
    void publishActivity_shouldThrowConflict_whenCategoryIsDisabled() {
        when(venueMapper.selectById(2L)).thenReturn(venue(VenueStatus.ENABLED));
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.DISABLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动分类已停用，不能发布活动",
                        exception.getMessage()
                )
        );
        verify(venueMapper).selectByIdForShare(2L);
        verify(activityMapper).selectByIdForUpdate(100L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("场馆已停用时不能发布活动")
    void publishActivity_shouldThrowConflict_whenVenueIsDisabled() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L)).thenReturn(venue(VenueStatus.DISABLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场馆已停用，不能发布活动",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectByIdForUpdate(100L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("没有可预约未来场次时不能发布活动")
    void publishActivity_shouldThrowConflict_whenNoPublishableSessionExists() {
        stubEnabledReferencesForPublishing();
        when(activitySessionMapper.countPublishableByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(0L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动至少需要一个可预约的未来场次才能发布",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).publishDraft(
                100L,
                FIXED_NOW
        );
    }

    @Test
    @DisplayName("读取后状态变化导致发布失败时返回冲突")
    void publishActivity_shouldThrowConflict_whenUpdateFails() {
        stubEnabledReferencesForPublishing();
        when(activitySessionMapper.countPublishableByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1L);
        when(activityMapper.publishDraft(
                100L,
                FIXED_NOW
        )).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.publishActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动状态已变化，请刷新后重试",
                        exception.getMessage()
                )
        );
    }

    @Test
    @DisplayName("已发布活动无人预约候补时同步取消未来场次")
    void cancelActivity_shouldCancelActivityAndFutureSessions_whenNoUserIsAffected() {
        Activity activity = activity(ActivityStatus.PUBLISHED);
        when(activityMapper.selectById(100L)).thenReturn(activity);
        when(activitySessionMapper.countFutureScheduledByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(2L);
        when(reservationOrderMapper.countConfirmedForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(0L);
        when(activityMapper.cancelPublished(
                100L,
                FIXED_NOW
        )).thenReturn(1);
        when(activitySessionMapper.cancelFutureScheduledByActivityId(
                100L,
                FIXED_NOW,
                FIXED_NOW
        )).thenReturn(2);

        AdminActivityResponse response = activityService.cancelActivity(100L);

        verify(activityMapper).cancelPublished(
                100L,
                FIXED_NOW
        );
        Activity cancelledActivity = activity;
        assertAll(
                () -> assertEquals(
                        ActivityStatus.CANCELLED,
                        cancelledActivity.getStatus()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        cancelledActivity.getUpdatedAt()
                ),
                () -> assertEquals(
                        ActivityStatus.CANCELLED,
                        response.status()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        response.updatedAt()
                )
        );
        verify(activitySessionMapper).cancelFutureScheduledByActivityId(
                100L,
                FIXED_NOW,
                FIXED_NOW
        );
    }

    @Test
    @DisplayName("草稿活动不能执行取消流程")
    void cancelActivity_shouldThrowConflict_whenActivityIsDraft() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "只有已发布活动可以取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
        verify(activityMapper).selectByIdForUpdate(100L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("已经取消的活动不能重复取消")
    void cancelActivity_shouldThrowConflict_whenActivityIsAlreadyCancelled() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.CANCELLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动已经取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
        verify(activityMapper).selectByIdForUpdate(100L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("没有未来正常场次的活动不能取消")
    void cancelActivity_shouldThrowConflict_whenNoFutureSessionExists() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.countFutureScheduledByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(0L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动没有可以取消的未来场次",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
        verify(
                activityMapper,
                never()
        ).cancelPublished(
                100L,
                FIXED_NOW
        );
    }

    @Test
    @DisplayName("未来场次存在有效预约时暂时不能取消活动")
    void cancelActivity_shouldThrowConflict_whenConfirmedReservationExists() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.countFutureScheduledByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(2L);
        when(reservationOrderMapper.countConfirmedForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动的未来场次已有用户预约，暂时不能直接取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(waitlistEntryMapper);
        verify(
                activityMapper,
                never()
        ).cancelPublished(
                100L,
                FIXED_NOW
        );
    }

    @Test
    @DisplayName("未来场次存在候补用户时暂时不能取消活动")
    void cancelActivity_shouldThrowConflict_whenWaitingUserExists() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.countFutureScheduledByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(2L);
        when(reservationOrderMapper.countConfirmedForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动的未来场次仍有用户候补，暂时不能直接取消",
                        exception.getMessage()
                )
        );
        verify(
                activityMapper,
                never()
        ).cancelPublished(
                100L,
                FIXED_NOW
        );
    }

    @Test
    @DisplayName("读取后状态变化时停止批量取消场次并返回冲突")
    void cancelActivity_shouldThrowConflict_whenActivityUpdateFails() {
        stubNoAffectedUserForCancellation();
        when(activityMapper.cancelPublished(
                100L,
                FIXED_NOW
        )).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动状态已变化，请刷新后重试",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).cancelFutureScheduledByActivityId(
                anyLong(),
                any(LocalDateTime.class),
                any(LocalDateTime.class)
        );
    }

    @Test
    @DisplayName("批量取消的场次数量不一致时抛出服务器异常")
    void cancelActivity_shouldThrowInternalServerError_whenSessionUpdateIsIncomplete() {
        stubNoAffectedUserForCancellation();
        when(activityMapper.cancelPublished(
                100L,
                FIXED_NOW
        )).thenReturn(1);
        when(activitySessionMapper.cancelFutureScheduledByActivityId(
                100L,
                FIXED_NOW,
                FIXED_NOW
        )).thenReturn(1);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityService.cancelActivity(100L)
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动场次批量取消失败",
                        exception.getMessage()
                )
        );
    }

    private CreateActivityRequest validRequest() {
        return new CreateActivityRequest(
                1L,
                2L,
                "  城市夏日音乐节  ",
                "  面向年轻人的户外音乐活动  ",
                "  这里是活动详细介绍  ",
                "  /images/music.jpg  "
        );
    }

    private void stubNoAffectedUserForCancellation() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.countFutureScheduledByActivityId(
                100L,
                FIXED_NOW
        ))
                .thenReturn(2L);
        when(reservationOrderMapper.countConfirmedForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingForFutureScheduledSessions(
                100L,
                FIXED_NOW
        )).thenReturn(0L);
    }

    private void stubEnabledReferencesForPublishing() {
        when(activityMapper.selectById(100L))
                .thenReturn(activity(ActivityStatus.DRAFT));
        when(activityCategoryMapper.selectById(1L))
                .thenReturn(category(ActivityCategoryStatus.ENABLED));
        when(venueMapper.selectById(2L)).thenReturn(venue(VenueStatus.ENABLED));
    }

    private Activity activity(ActivityStatus status) {
        Activity activity = new Activity();
        activity.setId(100L);
        activity.setCategoryId(1L);
        activity.setVenueId(2L);
        activity.setCreatorId(10L);
        activity.setTitle("城市夏日音乐节");
        activity.setSummary("面向年轻人的户外音乐活动");
        activity.setDescription("这里是活动详细介绍");
        activity.setCoverUrl("/images/music.jpg");
        activity.setStatus(status);
        if (status != ActivityStatus.DRAFT) {
            activity.setPublishedAt(LocalDateTime.of(
                    2026,
                    8,
                    1,
                    10,
                    0
            ));
        }
        activity.setCreatedAt(LocalDateTime.of(
                2026,
                7,
                20,
                10,
                0
        ));
        activity.setUpdatedAt(LocalDateTime.of(
                2026,
                8,
                1,
                10,
                0
        ));
        return activity;
    }

    private AdminActivityListRow activityListRow() {
        AdminActivityListRow row = new AdminActivityListRow();
        row.setId(100L);
        row.setCategoryId(1L);
        row.setCategoryName("音乐");
        row.setVenueId(2L);
        row.setVenueName("城市文化中心");
        row.setCreatorId(10L);
        row.setTitle("城市夏日音乐节");
        row.setSummary("面向年轻人的户外音乐活动");
        row.setCoverUrl("/images/music.jpg");
        row.setStatus(ActivityStatus.DRAFT);
        row.setCreatedAt(LocalDateTime.of(
                2026,
                8,
                30,
                10,
                0
        ));
        row.setUpdatedAt(LocalDateTime.of(
                2026,
                8,
                30,
                11,
                0
        ));
        return row;
    }

    private PublicActivityListRow publicActivityListRow() {
        PublicActivityListRow row = new PublicActivityListRow();
        row.setId(100L);
        row.setTitle("城市夏日音乐节");
        row.setSummary("面向年轻人的户外音乐活动");
        row.setCoverUrl("/images/music.jpg");
        row.setCategoryId(1L);
        row.setCategoryName("音乐");
        row.setVenueId(2L);
        row.setVenueName("锦江青年剧场");
        row.setCity("成都");
        row.setDistrict("锦江区");
        row.setAddress("红星路三段88号");
        row.setNextSessionStartTime(LocalDateTime.of(
                2026,
                9,
                2,
                19,
                30
        ));
        return row;
    }

    private PublicActivityDetailRow publicActivityDetailRow() {
        PublicActivityDetailRow row = new PublicActivityDetailRow();
        row.setId(100L);
        row.setTitle("城市夏日音乐节");
        row.setSummary("面向年轻人的户外音乐活动");
        row.setDescription("这里是活动详细介绍");
        row.setCoverUrl("/images/music.jpg");
        row.setCategoryId(1L);
        row.setCategoryName("音乐");
        row.setCategoryIconUrl("/icons/music.svg");
        row.setVenueId(2L);
        row.setVenueName("锦江青年剧场");
        row.setCity("成都");
        row.setDistrict("锦江区");
        row.setAddress("红星路三段88号");
        row.setVenueDescription("场馆东门旁");
        row.setContactPhone("028-12345678");
        row.setPublishedAt(LocalDateTime.of(
                2026,
                8,
                1,
                10,
                0
        ));
        return row;
    }

    private ActivitySession publicActivitySession() {
        ActivitySession session = new ActivitySession();
        session.setId(1000L);
        session.setActivityId(100L);
        session.setStartTime(LocalDateTime.of(
                2026,
                9,
                2,
                19,
                30
        ));
        session.setEndTime(LocalDateTime.of(
                2026,
                9,
                2,
                21,
                30
        ));
        session.setBookingStartTime(LocalDateTime.of(
                2026,
                8,
                20,
                10,
                0
        ));
        session.setBookingEndTime(LocalDateTime.of(
                2026,
                9,
                2,
                18,
                30
        ));
        session.setLocationDetail("二层A厅");
        session.setCapacity(200);
        session.setRemainingCapacity(80);
        return session;
    }

    private ActivityCategory category(ActivityCategoryStatus status) {
        ActivityCategory category = new ActivityCategory();
        category.setId(1L);
        category.setStatus(status);
        return category;
    }

    private Venue venue(VenueStatus status) {
        Venue venue = new Venue();
        venue.setId(2L);
        venue.setStatus(status);
        return venue;
    }
}
