package com.localhub.activitysession.service.impl;

import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activitychange.service.ActivityChangeService;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.dto.AdminActivitySessionResponse;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("活动场次业务")
class ActivitySessionServiceImplTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-08-30T08:00:00Z"),
            ZoneOffset.UTC
    );

    @Mock
    private ActivitySessionMapper activitySessionMapper;

    @Mock
    private ActivityMapper activityMapper;

    @Mock
    private ReservationOrderMapper reservationOrderMapper;

    @Mock
    private WaitlistEntryMapper waitlistEntryMapper;

    private ActivitySessionServiceImpl activitySessionService;

    @BeforeEach
    void setUp() {
        Mockito.lenient().when(activityMapper.selectByIdForShare(ArgumentMatchers.anyLong()))
                .thenAnswer(call -> activityMapper.selectById((Long) call.getArgument(0)));
        Mockito.lenient().when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenAnswer(call -> activitySessionMapper.selectById(100L));
        activitySessionService = new ActivitySessionServiceImpl(
                activitySessionMapper,
                activityMapper,
                reservationOrderMapper,
                waitlistEntryMapper,
                FIXED_CLOCK,
                Mockito.mock(ActivityChangeService.class),
                Mockito.mock(PublicActivityDetailSnapshot.class)
        );
    }

    @ParameterizedTest(name = "活动状态为 {0} 时允许新增未来场次")
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "PUBLISHED"})
    @DisplayName("草稿和已发布活动都可以新增未来场次")
    void createSession_shouldInitializeFields_whenActivityAllowsNewSession(
            ActivityStatus activityStatus) {
        CreateActivitySessionRequest request = validRequest();
        when(activityMapper.selectById(10L)).thenReturn(activity(activityStatus));
        when(activitySessionMapper.insert(any(ActivitySession.class)))
                .thenAnswer(invocation -> {
                    ActivitySession session = invocation.getArgument(0);
                    session.setId(100L);
                    return 1;
                });

        AdminActivitySessionResponse response =
                activitySessionService.createSession(
                        10L,
                        request
                );

        ArgumentCaptor<ActivitySession> captor =
                ArgumentCaptor.forClass(ActivitySession.class);
        verify(activitySessionMapper).insert(captor.capture());
        ActivitySession insertedSession = captor.getValue();

        assertAll(
                "检查写入数据库的场次",
                () -> assertEquals(
                        10L,
                        insertedSession.getActivityId()
                ),
                () -> assertEquals(
                        request.startTime(),
                        insertedSession.getStartTime()
                ),
                () -> assertEquals(
                        request.endTime(),
                        insertedSession.getEndTime()
                ),
                () -> assertEquals(
                        request.bookingStartTime(),
                        insertedSession.getBookingStartTime()
                ),
                () -> assertEquals(
                        request.bookingEndTime(),
                        insertedSession.getBookingEndTime()
                ),
                () -> assertEquals(
                        "二层A厅",
                        insertedSession.getLocationDetail()
                ),
                () -> assertEquals(
                        100,
                        insertedSession.getCapacity()
                ),
                () -> assertEquals(
                        100,
                        insertedSession.getRemainingCapacity()
                ),
                () -> assertEquals(
                        ActivitySessionStatus.SCHEDULED,
                        insertedSession.getStatus()
                ),
                () -> assertNotNull(insertedSession.getCreatedAt()),
                () -> assertEquals(
                        insertedSession.getCreatedAt(),
                        insertedSession.getUpdatedAt()
                )
        );
        assertAll(
                "检查返回给管理端的场次",
                () -> assertEquals(
                        100L,
                        response.id()
                ),
                () -> assertEquals(
                        10L,
                        response.activityId()
                ),
                () -> assertEquals(
                        100,
                        response.capacity()
                ),
                () -> assertEquals(
                        100,
                        response.remainingCapacity()
                ),
                () -> assertEquals(
                        ActivitySessionStatus.SCHEDULED,
                        response.status()
                )
        );
    }

    @Test
    @DisplayName("活动不存在时不能创建场次")
    void createSession_shouldThrowNotFound_whenActivityDoesNotExist() {
        when(activityMapper.selectById(10L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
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
                        "活动不存在",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectByIdForShare(10L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("已取消活动不能新增场次")
    void createSession_shouldThrowConflict_whenActivityIsCancelled() {
        when(activityMapper.selectById(10L))
                .thenReturn(activity(ActivityStatus.CANCELLED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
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
                        "已取消的活动不能新增场次",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectByIdForShare(10L);
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("场次开始时间没有晚于当前时间时拒绝创建")
    void createSession_shouldThrowBadRequest_whenStartTimeIsNotFuture() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        CreateActivitySessionRequest request = new CreateActivitySessionRequest(
                now.minusHours(1),
                now.plusHours(1),
                now.minusDays(2),
                now.minusHours(2),
                null,
                100
        );
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
                        10L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次开始时间必须晚于当前时间",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).insert(any(ActivitySession.class));
    }

    @Test
    @DisplayName("已发布活动的预约已经结束时不能新增场次")
    void createSession_shouldThrowBadRequest_whenPublishedBookingHasEnded() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        CreateActivitySessionRequest request = new CreateActivitySessionRequest(
                now.plusDays(1),
                now.plusDays(1).plusHours(2),
                now.minusDays(2),
                now.minusHours(1),
                null,
                100
        );
        when(activityMapper.selectById(10L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
                        10L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已发布活动的场次预约结束时间必须晚于当前时间",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).insert(any(ActivitySession.class));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("invalidTimeRequests")
    @DisplayName("场次时间关系不正确时拒绝创建")
    void createSession_shouldThrowBadRequest_whenTimeOrderIsInvalid(
            CreateActivitySessionRequest request,
            String expectedMessage
    ) {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
                        10L,
                        request
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        expectedMessage,
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).insert(any(ActivitySession.class));
    }

    @Test
    @DisplayName("数据库未写入场次时抛出服务器异常")
    void createSession_shouldThrowInternalServerError_whenInsertAffectsNoRows() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.insert(any(ActivitySession.class))).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.createSession(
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
                        "活动场次创建失败",
                        exception.getMessage()
                )
        );
    }

    @Test
    @DisplayName("草稿场次没有关联数据时执行物理删除")
    void deleteDraftSession_shouldDeleteSession_whenDraftHasNoRelatedData() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));
        when(reservationOrderMapper.countBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.deleteDraftSession(
                10L,
                100L
        )).thenReturn(1);

        activitySessionService.deleteDraftSession(
                10L,
                100L
        );

        verify(activitySessionMapper).deleteDraftSession(
                10L,
                100L
        );
    }

    @ParameterizedTest(name = "活动状态为 {0} 时不能物理删除场次")
    @EnumSource(value = ActivityStatus.class, names = {"PUBLISHED", "CANCELLED"})
    @DisplayName("非草稿活动的场次不能物理删除")
    void deleteDraftSession_shouldThrowConflict_whenActivityIsNotDraft(
            ActivityStatus activityStatus) {
        when(activityMapper.selectById(10L)).thenReturn(activity(activityStatus));
        Mockito.doReturn(null).when(activitySessionMapper).selectByIdForUpdate(
                10L,
                100L
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.deleteDraftSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "只有草稿活动的场次可以删除",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
        verify(activitySessionMapper).selectByIdForUpdate(
                10L,
                100L
        );
        verifyNoMoreInteractions(activitySessionMapper);
    }

    @Test
    @DisplayName("草稿场次存在预约记录时拒绝物理删除")
    void deleteDraftSession_shouldThrowConflict_whenReservationExists() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));
        when(reservationOrderMapper.countBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.deleteDraftSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿场次存在预约记录，数据异常，不能删除",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(waitlistEntryMapper);
        verify(
                activitySessionMapper,
                never()
        ).deleteDraftSession(
                10L,
                100L
        );
    }

    @Test
    @DisplayName("草稿场次存在候补记录时拒绝物理删除")
    void deleteDraftSession_shouldThrowConflict_whenWaitlistExists() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));
        when(reservationOrderMapper.countBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.deleteDraftSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿场次存在候补记录，数据异常，不能删除",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        ).deleteDraftSession(
                10L,
                100L
        );
    }

    @Test
    @DisplayName("删除前活动状态发生变化时返回冲突")
    void deleteDraftSession_shouldThrowConflict_whenConditionalDeleteAffectsNoRows() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));
        when(reservationOrderMapper.countBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.deleteDraftSession(
                10L,
                100L
        )).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.deleteDraftSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动状态已发生变化，草稿场次删除失败",
                        exception.getMessage()
                )
        );
    }

    @ParameterizedTest(name = "活动状态为 {0} 且无人预约时允许修改场次")
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "PUBLISHED"})
    @DisplayName("草稿和已发布活动在无人预约时都可以修改场次")
    void updateSession_shouldUpdateAllFields_whenNoReservationExists(
            ActivityStatus activityStatus) {
        ActivitySession existingSession = session(100L);
        UpdateActivitySessionRequest request = validUpdateRequest(120);
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(existingSession);
        when(activityMapper.selectById(10L)).thenReturn(activity(activityStatus));
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        ))
                .thenReturn(1);

        AdminActivitySessionResponse response = activitySessionService.updateSession(
                10L,
                100L,
                request
        );

        ArgumentCaptor<ActivitySession> captor =
                ArgumentCaptor.forClass(ActivitySession.class);
        InOrder inOrder = inOrder(
                activitySessionMapper,
                activityMapper,
                reservationOrderMapper,
                waitlistEntryMapper
        );
        inOrder.verify(activityMapper).selectByIdForShare(10L);
        inOrder.verify(activitySessionMapper).selectByIdForUpdate(
                10L,
                100L
        );
        inOrder.verify(reservationOrderMapper).countConfirmedBySessionId(100L);
        if (activityStatus == ActivityStatus.PUBLISHED) {
            inOrder.verify(waitlistEntryMapper).countWaitingBySessionId(100L);
        }
        inOrder.verify(activitySessionMapper)
                .updateScheduledSession(
                captor.capture(),
                anyBoolean()
        );
        ActivitySession updatedSession = captor.getValue();
        assertAll(
                "检查修改后的场次",
                () -> assertEquals(
                        request.startTime(),
                        updatedSession.getStartTime()
                ),
                () -> assertEquals(
                        request.endTime(),
                        updatedSession.getEndTime()
                ),
                () -> assertEquals(
                        "三层B厅",
                        updatedSession.getLocationDetail()
                ),
                () -> assertEquals(
                        120,
                        updatedSession.getCapacity()
                ),
                () -> assertEquals(
                        120,
                        updatedSession.getRemainingCapacity()
                ),
                () -> assertEquals(
                        ActivitySessionStatus.SCHEDULED,
                        updatedSession.getStatus()
                ),
                () -> assertEquals(
                        LocalDateTime.now(FIXED_CLOCK),
                        updatedSession.getUpdatedAt()
                ),
                () -> assertEquals(
                        120,
                        response.remainingCapacity()
                )
        );
    }

    @Test
    @DisplayName("数据库中的场次状态并发变化时修改失败")
    void updateSession_shouldThrowConflict_whenConditionalUpdateAffectsNoRows() {
        ActivitySession existingSession = session(100L);
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(existingSession);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        ))
                .thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次状态已发生变化，请刷新后重试",
                        exception.getMessage()
                )
        );
    }

    @Test
    @DisplayName("已发布场次已有有效预约时拒绝修改容量")
    void updateSession_shouldThrowConflict_whenPublishedSessionHasReservation() {
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(session(100L));
        when(activityMapper.selectById(10L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次已有预约或候补，暂不支持调整容量",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        )
                .updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        );
    }

    @Test
    @DisplayName("已发布场次已有候补用户时拒绝修改容量")
    void updateSession_shouldThrowConflict_whenPublishedSessionHasWaitingUser() {
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(session(100L));
        when(activityMapper.selectById(10L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次已有预约或候补，暂不支持调整容量",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        )
                .updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        );
    }

    @Test
    @DisplayName("新总名额小于有效预约人数时拒绝修改")
    void updateSession_shouldThrowConflict_whenCapacityIsBelowConfirmedCount() {
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(session(100L));
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(80L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(50)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次总名额不能小于已预约人数",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        )
                .updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        );
    }

    @Test
    @DisplayName("场次不属于路径中的活动时返回不存在")
    void updateSession_shouldThrowNotFound_whenSessionBelongsToAnotherActivity() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动场次不存在",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectByIdForShare(10L);
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("正在取消的场次不能修改")
    void updateSession_shouldThrowConflict_whenSessionIsCancelling() {
        ActivitySession session = session(100L);
        session.setStatus(ActivitySessionStatus.CANCELLING);
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(session);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "正在取消的场次不能修改",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(reservationOrderMapper);
        verify(
                activitySessionMapper,
                never()
        )
                .updateScheduledSession(
                any(ActivitySession.class),
                anyBoolean()
        );
    }

    @Test
    @DisplayName("已取消场次不能修改")
    void updateSession_shouldThrowConflict_whenSessionIsCancelled() {
        ActivitySession session = session(100L);
        session.setStatus(ActivitySessionStatus.CANCELLED);
        when(activitySessionMapper.selectByIdForUpdate(
                10L,
                100L
        ))
                .thenReturn(session);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.updateSession(
                        10L,
                        100L,
                        validUpdateRequest(120)
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已取消的场次不能修改",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("已发布活动的未来场次无人预约候补时完成状态转换")
    void cancelSession_shouldCompleteStateTransition_whenNoUserIsAffected() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.SCHEDULED);
        when(activitySessionMapper.startCancellation(
                10L,
                100L,
                now
        )).thenReturn(1);
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.completeCancellation(
                10L,
                100L,
                now
        )).thenReturn(1);

        AdminActivitySessionResponse response =
                activitySessionService.cancelSession(
                        10L,
                        100L
                );

        assertAll(
                () -> assertEquals(
                        ActivitySessionStatus.CANCELLED,
                        existingSession.getStatus()
                ),
                () -> assertEquals(
                        100,
                        existingSession.getCapacity()
                ),
                () -> assertEquals(
                        100,
                        existingSession.getRemainingCapacity()
                ),
                () -> assertEquals(
                        now,
                        existingSession.getUpdatedAt()
                ),
                () -> assertEquals(
                        ActivitySessionStatus.CANCELLED,
                        response.status()
                )
        );
        verify(activitySessionMapper).startCancellation(
                10L,
                100L,
                now
        );
        verify(activitySessionMapper).completeCancellation(
                10L,
                100L,
                now
        );
        verify(activityMapper).selectByIdForShare(10L);
    }

    @Test
    @DisplayName("草稿活动的场次应该直接删除而不是取消")
    void cancelSession_shouldThrowConflict_whenActivityIsDraft() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "草稿活动的场次请直接删除",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("活动已经取消时无需单独取消场次")
    void cancelSession_shouldThrowConflict_whenActivityIsCancelled() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        when(activityMapper.selectById(10L))
                .thenReturn(activity(ActivityStatus.CANCELLED));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动已取消，无需单独取消场次",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("正在取消的场次不能重复取消")
    void cancelSession_shouldThrowConflict_whenSessionIsCancelling() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.CANCELLING);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次正在取消，请勿重复操作",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("已经取消的场次不能重复取消")
    void cancelSession_shouldThrowConflict_whenSessionIsAlreadyCancelled() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.CANCELLED);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次已经取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("已经开始的场次不能取消")
    void cancelSession_shouldThrowConflict_whenSessionHasStarted() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStartTime(now);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已经开始的场次不能取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("取消资格未取得但数据看起来仍可取消时提示并发冲突")
    void cancelSession_shouldThrowConflict_whenStateChangedConcurrently() {
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(activitySessionMapper.selectById(100L)).thenReturn(session(100L));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次状态已发生变化，请刷新后重试",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                reservationOrderMapper,
                waitlistEntryMapper
        );
    }

    @Test
    @DisplayName("场次存在有效预约时暂时不能直接取消")
    void cancelSession_shouldThrowConflict_whenConfirmedReservationExists() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.SCHEDULED);
        when(activitySessionMapper.startCancellation(
                10L,
                100L,
                now
        )).thenReturn(1);
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "该场次已有用户预约，暂时不能直接取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(waitlistEntryMapper);
        verify(
                activitySessionMapper,
                never()
        )
                .completeCancellation(
                10L,
                100L,
                now
        );
        verify(activityMapper).selectByIdForShare(10L);
    }

    @Test
    @DisplayName("场次存在正在候补记录时暂时不能直接取消")
    void cancelSession_shouldThrowConflict_whenWaitingUserExists() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.SCHEDULED);
        when(activitySessionMapper.startCancellation(
                10L,
                100L,
                now
        )).thenReturn(1);
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "该场次仍有用户候补，暂时不能直接取消",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        )
                .completeCancellation(
                10L,
                100L,
                now
        );
        verify(activityMapper).selectByIdForShare(10L);
    }

    @Test
    @DisplayName("完成取消状态转换失败时抛出服务器异常")
    void cancelSession_shouldThrowInternalServerError_whenCompletionAffectsNoRows() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        LocalDateTime now = LocalDateTime.now(FIXED_CLOCK);
        ActivitySession existingSession = session(100L);
        existingSession.setStatus(ActivitySessionStatus.SCHEDULED);
        when(activitySessionMapper.startCancellation(
                10L,
                100L,
                now
        )).thenReturn(1);
        when(activitySessionMapper.selectById(100L)).thenReturn(existingSession);
        when(reservationOrderMapper.countConfirmedBySessionId(100L)).thenReturn(0L);
        when(waitlistEntryMapper.countWaitingBySessionId(100L)).thenReturn(0L);
        when(activitySessionMapper.completeCancellation(
                10L,
                100L,
                now
        )).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activitySessionService.cancelSession(
                        10L,
                        100L
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动场次取消失败",
                        exception.getMessage()
                )
        );
        verify(activityMapper).selectByIdForShare(10L);
    }

    @Test
    @DisplayName("查询活动场次时转换为管理端响应")
    void listSessionsForAdmin_shouldReturnResponses_whenActivityExists() {
        when(activityMapper.selectById(10L)).thenReturn(activity(ActivityStatus.DRAFT));
        when(activitySessionMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(
                        session(100L),
                        session(101L)
                ));

        List<AdminActivitySessionResponse> responses =
                activitySessionService.listSessionsForAdmin(10L);

        assertAll(
                () -> assertEquals(
                        2,
                        responses.size()
                ),
                () -> assertEquals(
                        100L,
                        responses.get(0).id()
                ),
                () -> assertEquals(
                        101L,
                        responses.get(1).id()
                ),
                () -> assertEquals(
                        10L,
                        responses.get(0).activityId()
                )
        );
    }

    private static Stream<Arguments> invalidTimeRequests() {
        LocalDateTime startTime = LocalDateTime.of(
                2026,
                10,
                1,
                19,
                30
        );
        LocalDateTime endTime = LocalDateTime.of(
                2026,
                10,
                1,
                21,
                30
        );
        LocalDateTime bookingStartTime = LocalDateTime.of(
                2026,
                9,
                1,
                9,
                0
        );
        LocalDateTime bookingEndTime = LocalDateTime.of(
                2026,
                9,
                30,
                18,
                0
        );

        return Stream.of(
                Arguments.of(
                        new CreateActivitySessionRequest(
                                endTime,
                                startTime,
                                bookingStartTime,
                                bookingEndTime,
                                null,
                                100
                        ),
                        "场次开始时间必须早于结束时间"
                ),
                Arguments.of(
                        new CreateActivitySessionRequest(
                                startTime,
                                endTime,
                                bookingEndTime,
                                bookingStartTime,
                                null,
                                100
                        ),
                        "预约开始时间必须早于预约结束时间"
                ),
                Arguments.of(
                        new CreateActivitySessionRequest(
                                startTime,
                                endTime,
                                bookingStartTime,
                                startTime.plusMinutes(1),
                                null,
                                100
                        ),
                        "预约结束时间不能晚于场次开始时间"
                )
        );
    }

    private CreateActivitySessionRequest validRequest() {
        return new CreateActivitySessionRequest(
                LocalDateTime.of(
                        2026,
                        10,
                        1,
                        19,
                        30
                ),
                LocalDateTime.of(
                        2026,
                        10,
                        1,
                        21,
                        30
                ),
                LocalDateTime.of(
                        2026,
                        9,
                        1,
                        9,
                        0
                ),
                LocalDateTime.of(
                        2026,
                        9,
                        30,
                        18,
                        0
                ),
                "  二层A厅  ",
                100
        );
    }

    private UpdateActivitySessionRequest validUpdateRequest(Integer capacity) {
        return new UpdateActivitySessionRequest(
                LocalDateTime.of(
                        2026,
                        10,
                        2,
                        19,
                        30
                ),
                LocalDateTime.of(
                        2026,
                        10,
                        2,
                        21,
                        30
                ),
                validRequest().bookingStartTime(),
                validRequest().bookingEndTime(),
                "  三层B厅  ",
                capacity
        );
    }

    private Activity activity(ActivityStatus status) {
        Activity activity = new Activity();
        activity.setId(10L);
        activity.setStatus(status);
        return activity;
    }

    private ActivitySession session(Long id) {
        CreateActivitySessionRequest request = validRequest();
        ActivitySession session = new ActivitySession();
        session.setId(id);
        session.setActivityId(10L);
        session.setStartTime(request.startTime());
        session.setEndTime(request.endTime());
        session.setBookingStartTime(request.bookingStartTime());
        session.setBookingEndTime(request.bookingEndTime());
        session.setLocationDetail("二层A厅");
        session.setCapacity(100);
        session.setRemainingCapacity(100);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        return session;
    }
}
