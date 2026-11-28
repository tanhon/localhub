package com.localhub.reservation.service.impl;

import com.localhub.reservation.dto.ReservationListItemResponse;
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
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationDetailResponse;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.dto.ReservationQuery;
import com.localhub.reservation.mapper.model.ReservationListRow;
import com.localhub.reservation.mapper.model.ReservationDetailRow;
import java.util.List;
import com.localhub.reservation.mapper.ReservationOrderMapper;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("预约业务")
class ReservationServiceImplTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-09-19T10:00:00Z"),
            ZoneOffset.UTC
    );
    private static final LocalDateTime FIXED_NOW =
            LocalDateTime.now(FIXED_CLOCK);

    @Mock
    private AccountWriteGuard accountWriteGuard;
    @Mock
    private ActivityMapper activityMapper;

    @Mock
    private ActivitySessionMapper activitySessionMapper;

    @Mock
    private ReservationOrderMapper reservationOrderMapper;

    @Mock
    private WaitlistEntryMapper waitlistEntryMapper;

    @Mock
    private OutboxEventService outboxEventService;

    private ReservationServiceImpl reservationService;

    @Test
    void listReservations_shouldMapJoinedFieldsAndUseOffset() {
        var query = new ReservationQuery(
                ReservationStatus.CANCELLED,
                2,
                10
        );
        var row = new ReservationListRow();
        row.setId(500L);
        row.setSessionId(100L);
        row.setActivityId(20L);
        row.setActivityTitle("城市音乐会");
        row.setVenueName("文化中心");
        row.setStatus(ReservationStatus.CANCELLED);
        row.setStartTime(FIXED_NOW.plusDays(1));
        row.setEndTime(FIXED_NOW.plusDays(1).plusHours(2));
        row.setReservedAt(FIXED_NOW.minusHours(1));
        row.setCancelledAt(FIXED_NOW);
        when(reservationOrderMapper.countForUser(
                1L,
                query
        )).thenReturn(11L);
        when(reservationOrderMapper.selectPageForUser(
                1L,
                query,
                10L
        ))
                .thenReturn(List.of(row));

        var result = reservationService.listReservations(
                1L,
                query
        );
        assertEquals(
                11,
                result.total()
        );
        assertEquals(
                2,
                result.totalPages()
        );
        assertEquals(
                2,
                result.pageNum()
        );
        assertEquals(
                10,
                result.pageSize()
        );
        assertEquals(
                new ReservationListItemResponse(
                        500L,
                        100L,
                        20L,
                        "城市音乐会",
                        "文化中心",
                        row.getStartTime(),
                        row.getEndTime(),
                        ReservationStatus.CANCELLED,
                        row.getReservedAt(),
                        FIXED_NOW
                ),
                result.records().getFirst()
        );
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5})
    void listReservations_shouldSkipRowQuery_whenPageIsEmpty(long total) {
        var query = new ReservationQuery(
                null,
                2,
                10
        );
        when(reservationOrderMapper.countForUser(
                1L,
                query
        )).thenReturn(total);
        var result = reservationService.listReservations(
                1L,
                query
        );
        assertEquals(
                total,
                result.total()
        );
        assertEquals(
                List.of(),
                result.records()
        );
        verify(
                reservationOrderMapper,
                never()
        ).selectPageForUser(
                1L,
                query,
                10L
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void listReservations_shouldRejectMissingIdentity(Long userId) {
        var exception = assertThrows(
                BusinessException.class,
                () -> reservationService.listReservations(
                        userId,
                        new ReservationQuery(
                                null,
                                null,
                                null
                        )
                )
        );
        assertEquals(
                ErrorCode.UNAUTHORIZED,
                exception.getErrorCode()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    void listReservations_shouldRejectInvalidPageBeforeQuery() {
        for (var query : List.of(
                new ReservationQuery(
                        null,
                        0,
                        10
                ),
                new ReservationQuery(
                        null,
                        1,
                        0
                ),
                new ReservationQuery(
                        null,
                        1,
                        101
                )
        )) {
            assertEquals(
                    ErrorCode.BAD_REQUEST,
                    assertThrows(
                            BusinessException.class,
                            () -> reservationService.listReservations(
                                    1L,
                                    query
                            )
                    ).getErrorCode()
            );
        }
        assertThrows(
                BusinessException.class,
                () -> reservationService.listReservations(
                        1L,
                        null
                )
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    void reservationQuery_shouldApplyDefaultsAndAvoidOffsetOverflow() {
        var query = new ReservationQuery(
                null,
                null,
                null
        );
        assertEquals(
                1,
                query.pageNum()
        );
        assertEquals(
                10,
                query.pageSize()
        );
        assertEquals(
                214748364600L,
                new ReservationQuery(
                        null,
                        Integer.MAX_VALUE,
                        100
                ).offset()
        );
    }

    @BeforeEach
    void setUp() {
        reservationService = new ReservationServiceImpl(
                accountWriteGuard,
                activityMapper,
                activitySessionMapper,
                reservationOrderMapper,
                waitlistEntryMapper,
                outboxEventService,
                FIXED_CLOCK,
                false
        );
    }

    @Test
    @DisplayName("资格有效时先扣减名额再保存已确认订单")
    void createReservation_shouldDeductCapacityAndSaveOrder_whenEligible() {
        stubEligibleReservation(session(5));
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(0L);
        when(activitySessionMapper.decrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1);
        when(reservationOrderMapper.insert(any(ReservationOrder.class)))
                .thenAnswer(invocation -> {
                    ReservationOrder order = invocation.getArgument(0);
                    order.setId(500L);
                    return 1;
                });

        ReservationResponse response = reservationService.createReservation(
                1L,
                new CreateReservationRequest(100L),
                "0"
        );

        ArgumentCaptor<ReservationOrder> orderCaptor =
                ArgumentCaptor.forClass(ReservationOrder.class);
        verify(reservationOrderMapper).insert(orderCaptor.capture());
        ReservationOrder savedOrder = orderCaptor.getValue();
        assertAll(
                () -> assertEquals(
                        1L,
                        savedOrder.getUserId()
                ),
                () -> assertEquals(
                        100L,
                        savedOrder.getSessionId()
                ),
                () -> assertEquals(
                        ReservationStatus.CONFIRMED,
                        savedOrder.getStatus()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        savedOrder.getReservedAt()
                ),
                () -> assertNull(savedOrder.getCancelledAt()),
                () -> assertEquals(
                        FIXED_NOW,
                        savedOrder.getCreatedAt()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        savedOrder.getUpdatedAt()
                ),
                () -> assertEquals(
                        500L,
                        response.id()
                ),
                () -> assertEquals(
                        100L,
                        response.sessionId()
                ),
                () -> assertEquals(
                        ReservationStatus.CONFIRMED,
                        response.status()
                )
        );

        InOrder writeOrder = inOrder(
                activitySessionMapper,
                reservationOrderMapper
        );
        writeOrder.verify(activitySessionMapper)
                .decrementRemainingCapacity(
                100L,
                FIXED_NOW
        );
        writeOrder.verify(reservationOrderMapper).insert(savedOrder);
    }

    @Test
    @DisplayName("预约开放时刻可以提交预约")
    void createReservation_shouldAllowReservation_atBookingStartTime() {
        ActivitySession session = session(1);
        session.setBookingStartTime(FIXED_NOW);
        stubEligibleReservation(session);
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(0L);
        when(activitySessionMapper.decrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1);
        when(reservationOrderMapper.insert(any(ReservationOrder.class))).thenReturn(1);

        ReservationResponse response = reservationService.createReservation(
                1L,
                new CreateReservationRequest(100L),
                "0"
        );

        assertEquals(
                ReservationStatus.CONFIRMED,
                response.status()
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    @DisplayName("临时用户ID无效时要求先登录")
    void createReservation_shouldThrowUnauthorized_whenUserIdIsInvalid(Long userId) {
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        userId,
                        new CreateReservationRequest(100L),
                        "0"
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
                activitySessionMapper,
                activityMapper,
                reservationOrderMapper
        );
    }

    @Test
    @DisplayName("场次不存在时返回资源不存在")
    void createReservation_shouldThrowNotFound_whenSessionDoesNotExist() {

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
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
        verifyNoInteractions(
                activityMapper,
                reservationOrderMapper
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "CANCELLED"})
    @DisplayName("活动未发布或已取消时不能预约")
    void createReservation_shouldThrowConflict_whenActivityIsNotPublished(
            ActivityStatus status) {
        ActivitySession session = session(5);
        when(activitySessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(activitySessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity(status));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动尚未发布或已经取消",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("已取消场次不能预约")
    void createReservation_shouldThrowConflict_whenSessionIsCancelled() {
        ActivitySession session = session(5);
        session.setStatus(ActivitySessionStatus.CANCELLED);
        stubEligibleReservation(session);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "活动场次已经取消",
                exception.getMessage()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("预约尚未开放时不能预约")
    void createReservation_shouldThrowConflict_whenBookingHasNotStarted() {
        ActivitySession session = session(5);
        session.setBookingStartTime(FIXED_NOW.plusMinutes(1));
        stubEligibleReservation(session);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "预约尚未开放",
                exception.getMessage()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("预约截止时刻不能预约")
    void createReservation_shouldThrowConflict_atBookingEndTime() {
        ActivitySession session = session(5);
        session.setBookingEndTime(FIXED_NOW);
        stubEligibleReservation(session);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "预约已经截止",
                exception.getMessage()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("场次已经开始时不能预约")
    void createReservation_shouldThrowConflict_whenSessionHasStarted() {
        ActivitySession session = session(5);
        session.setStartTime(FIXED_NOW);
        stubEligibleReservation(session);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "活动场次已经开始",
                exception.getMessage()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("场次没有剩余名额时不能预约")
    void createReservation_shouldThrowConflict_whenCapacityIsEmpty() {
        stubEligibleReservation(session(0));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "场次名额不足",
                exception.getMessage()
        );
        verifyNoInteractions(reservationOrderMapper);
    }

    @Test
    @DisplayName("用户已有有效预约时拒绝重复预约")
    void createReservation_shouldThrowConflict_whenConfirmedOrderAlreadyExists() {
        stubEligibleReservation(session(5));
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "你已经预约过该场次",
                exception.getMessage()
        );
        verify(
                activitySessionMapper,
                never()
        )
                .decrementRemainingCapacity(
                100L,
                FIXED_NOW
        );
        verify(
                reservationOrderMapper,
                never()
        ).insert(any(ReservationOrder.class));
    }

    @Test
    @DisplayName("并发条件变化导致扣减失败时不保存订单")
    void createReservation_shouldThrowConflict_whenConditionalDeductionFails() {
        stubEligibleReservation(session(1));
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(0L);
        when(activitySessionMapper.decrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                "场次名额不足或预约状态已变化，请刷新后重试",
                exception.getMessage()
        );
        verify(
                reservationOrderMapper,
                never()
        ).insert(any(ReservationOrder.class));
    }

    @Test
    @DisplayName("并发重复订单触发唯一约束时返回重复预约")
    void createReservation_shouldThrowConflict_whenUniqueConstraintRejectsOrder() {
        stubEligibleReservation(session(2));
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(0L);
        when(activitySessionMapper.decrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1);
        DuplicateKeyException duplicateKeyException =
                new DuplicateKeyException("duplicate reservation");
        when(reservationOrderMapper.insert(any(ReservationOrder.class)))
                .thenThrow(duplicateKeyException);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "你已经预约过该场次",
                        exception.getMessage()
                ),
                () -> assertSame(
                        duplicateKeyException,
                        exception.getCause()
                )
        );
    }

    @Test
    @DisplayName("订单未成功写入时抛出服务器异常")
    void createReservation_shouldThrowInternalServerError_whenInsertAffectsNoRows() {
        stubEligibleReservation(session(2));
        when(reservationOrderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        ))
                .thenReturn(0L);
        when(activitySessionMapper.decrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1);
        when(reservationOrderMapper.insert(any(ReservationOrder.class))).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "预约订单保存失败",
                        exception.getMessage()
                )
        );
    }

    @Test
    @DisplayName("有效预约取消成功时恢复一个场次名额")
    void cancelReservation_shouldCancelOrderAndRestoreCapacity_whenEligible() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        ActivitySession session = session(0);
        stubCancellableReservation(
                order,
                session
        );
        when(reservationOrderMapper.cancelConfirmed(
                500L,
                1L,
                100L,
                FIXED_NOW
        )).thenReturn(1);
        when(activitySessionMapper.incrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(1);

        ReservationResponse response = reservationService.cancelReservation(
                1L,
                500L,
                "0"
        );

        assertAll(
                () -> assertEquals(
                        ReservationStatus.CANCELLED,
                        order.getStatus()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        order.getCancelledAt()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        order.getUpdatedAt()
                ),
                () -> assertEquals(
                        500L,
                        response.id()
                ),
                () -> assertEquals(
                        100L,
                        response.sessionId()
                ),
                () -> assertEquals(
                        ReservationStatus.CANCELLED,
                        response.status()
                ),
                () -> assertEquals(
                        FIXED_NOW,
                        response.cancelledAt()
                )
        );

        InOrder cancellationOrder = inOrder(
                reservationOrderMapper,
                activitySessionMapper
        );
        cancellationOrder.verify(reservationOrderMapper).selectById(500L);
        cancellationOrder.verify(activitySessionMapper)
                .selectBySessionIdForUpdate(100L);
        cancellationOrder.verify(reservationOrderMapper).cancelConfirmed(
                500L,
                1L,
                100L,
                FIXED_NOW
        );
        cancellationOrder.verify(activitySessionMapper)
                .incrementRemainingCapacity(
                100L,
                FIXED_NOW
        );
        verifyNoInteractions(waitlistEntryMapper, outboxEventService);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    @DisplayName("预约订单ID无效时拒绝取消")
    void cancelReservation_shouldThrowBadRequest_whenReservationIdIsInvalid(
            Long reservationId) {
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        reservationId,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.BAD_REQUEST,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "预约订单ID必须大于0",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityMapper,
                activitySessionMapper,
                reservationOrderMapper
        );
    }

    @Test
    @DisplayName("预约订单不存在时返回资源不存在")
    void cancelReservation_shouldThrowNotFound_whenOrderDoesNotExist() {
        when(reservationOrderMapper.selectById(500L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "预约订单不存在",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityMapper,
                activitySessionMapper
        );
    }

    @Test
    @DisplayName("不能取消其他用户的预约订单")
    void cancelReservation_shouldThrowNotFound_whenOrderBelongsToAnotherUser() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        order.setUserId(2L);
        when(reservationOrderMapper.selectById(500L)).thenReturn(order);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.NOT_FOUND,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "预约订单不存在",
                        exception.getMessage()
                )
        );
        verifyNoInteractions(
                activityMapper,
                activitySessionMapper
        );
    }

    @Test
    @DisplayName("预约对应场次不存在时返回资源不存在")
    void cancelReservation_shouldThrowNotFound_whenSessionDoesNotExist() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        when(reservationOrderMapper.selectById(500L)).thenReturn(order);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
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
        verify(
                reservationOrderMapper,
                never()
        ).cancelConfirmed(
                any(),
                any(),
                any(),
                any()
        );
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = {"CANCELLED", "COMPLETED"})
    @DisplayName("非已确认订单不能取消")
    void cancelReservation_shouldThrowConflict_whenOrderIsNotConfirmed(
            ReservationStatus status) {
        ReservationOrder order = reservationOrder(status);
        stubCancellableReservation(
                order,
                session(0)
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "当前预约状态不允许取消",
                        exception.getMessage()
                )
        );
        verify(
                reservationOrderMapper,
                never()
        ).cancelConfirmed(
                any(),
                any(),
                any(),
                any()
        );
        verify(
                activitySessionMapper,
                never()
        )
                .incrementRemainingCapacity(
                any(),
                any()
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivitySessionStatus.class,
            names = {"CANCELLING", "CANCELLED"})
    @DisplayName("非正常安排状态的场次不能由用户取消预约")
    void cancelReservation_shouldThrowConflict_whenSessionIsNotScheduled(
            ActivitySessionStatus status) {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        ActivitySession session = session(0);
        session.setStatus(status);
        stubCancellableReservation(
                order,
                session
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动场次状态已变化，暂时不能取消预约",
                        exception.getMessage()
                )
        );
        verify(
                reservationOrderMapper,
                never()
        ).cancelConfirmed(
                any(),
                any(),
                any(),
                any()
        );
    }

    @Test
    @DisplayName("预约截止时刻不能再取消预约")
    void cancelReservation_shouldThrowConflict_atBookingEndTime() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        ActivitySession session = session(0);
        session.setBookingEndTime(FIXED_NOW);
        stubCancellableReservation(
                order,
                session
        );

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "已经超过预约取消时间",
                        exception.getMessage()
                )
        );
        verify(
                reservationOrderMapper,
                never()
        ).cancelConfirmed(
                any(),
                any(),
                any(),
                any()
        );
    }

    @Test
    @DisplayName("并发状态变化导致订单取消失败时不恢复名额")
    void cancelReservation_shouldNotRestoreCapacity_whenConditionalCancelFails() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        stubCancellableReservation(
                order,
                session(0)
        );
        when(reservationOrderMapper.cancelConfirmed(
                500L,
                1L,
                100L,
                FIXED_NOW
        )).thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "预约状态已变化，请刷新后重试",
                        exception.getMessage()
                )
        );
        verify(
                activitySessionMapper,
                never()
        )
                .incrementRemainingCapacity(
                any(),
                any()
        );
    }

    @Test
    @DisplayName("名额恢复失败时取消预约整体失败")
    void cancelReservation_shouldThrowConflict_whenCapacityRestoreFails() {
        ReservationOrder order = reservationOrder(ReservationStatus.CONFIRMED);
        stubCancellableReservation(
                order,
                session(0)
        );
        when(reservationOrderMapper.cancelConfirmed(
                500L,
                1L,
                100L,
                FIXED_NOW
        )).thenReturn(1);
        when(activitySessionMapper.incrementRemainingCapacity(
                100L,
                FIXED_NOW
        ))
                .thenReturn(0);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        1L,
                        500L,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次状态已变化，取消预约失败",
                        exception.getMessage()
                )
        );
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    @DisplayName("预约详情映射完整字段，所有订单状态都能查询且不调用写入方法")
    void getReservationDetail_shouldMapOwnedOrderWithoutCheckingBookingEligibility(ReservationStatus status) {
        var row = detailRow(status);
        when(reservationOrderMapper.selectDetailForUser(
                7L,
                1001L
        )).thenReturn(row);

        var result = reservationService.getReservationDetail(
                7L,
                1001L
        );

        assertEquals(
                new ReservationDetailResponse(
                        1001L,
                        100L,
                        20L,
                        "周末城市摄影",
                        "城市文化中心",
                        "测试城市",
                        "中心区",
                        "测试路100号",
                        "二层203活动室",
                        FIXED_NOW.plusDays(1),
                        FIXED_NOW.plusDays(1).plusHours(2),
                        status,
                        FIXED_NOW.minusDays(1),
                        status == ReservationStatus.CANCELLED ? FIXED_NOW : null
                ),
                result
        );
        verify(reservationOrderMapper).selectDetailForUser(
                7L,
                1001L
        );
        verifyNoMoreInteractions(reservationOrderMapper);
        verifyNoInteractions(
                activityMapper,
                activitySessionMapper,
                waitlistEntryMapper
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void getReservationDetail_shouldRejectMissingOrInvalidIdentity(Long userId) {
        var failure = assertThrows(
                BusinessException.class,
                () -> reservationService.getReservationDetail(
                        userId,
                        1001L
                )
        );

        assertEquals(
                ErrorCode.UNAUTHORIZED,
                failure.getErrorCode()
        );
        verifyNoInteractions(
                reservationOrderMapper,
                activityMapper,
                activitySessionMapper,
                waitlistEntryMapper
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void getReservationDetail_shouldRejectInvalidOrderIdBeforeQuery(Long reservationId) {
        var failure = assertThrows(
                BusinessException.class,
                () -> reservationService.getReservationDetail(
                        7L,
                        reservationId
                )
        );

        assertEquals(
                ErrorCode.BAD_REQUEST,
                failure.getErrorCode()
        );
        verifyNoInteractions(
                reservationOrderMapper,
                activityMapper,
                activitySessionMapper,
                waitlistEntryMapper
        );
    }

    @Test
    void getReservationDetail_shouldReturnNotFoundWhenOwnedQueryDoesNotMatch() {
        var failure = assertThrows(
                BusinessException.class,
                () -> reservationService.getReservationDetail(
                        7L,
                        1001L
                )
        );

        assertEquals(
                ErrorCode.NOT_FOUND,
                failure.getErrorCode()
        );
        assertEquals(
                "预约订单不存在",
                failure.getMessage()
        );
        verify(reservationOrderMapper).selectDetailForUser(
                7L,
                1001L
        );
        verifyNoMoreInteractions(reservationOrderMapper);
    }

    @Test
    void getReservationDetail_shouldPreserveNullableDisplayFields() {
        var row = detailRow(ReservationStatus.CONFIRMED);
        row.setDistrict(null);
        row.setLocationDetail(null);
        when(reservationOrderMapper.selectDetailForUser(
                7L,
                1001L
        )).thenReturn(row);

        var result = reservationService.getReservationDetail(
                7L,
                1001L
        );

        assertNull(result.district());
        assertNull(result.locationDetail());
        assertNull(result.cancelledAt());
        assertEquals(
                "测试路100号",
                result.address()
        );
    }

    @Test
    void getReservationDetail_shouldPropagateDatabaseFailureInsteadOfReturningNotFound() {
        var failure = new DataAccessResourceFailureException("测试注入的详情查询异常");
        when(reservationOrderMapper.selectDetailForUser(
                7L,
                1001L
        )).thenThrow(failure);

        assertSame(
                failure,
                assertThrows(
                        DataAccessResourceFailureException.class,
                        () -> reservationService.getReservationDetail(
                                7L,
                                1001L
                        )
                )
        );
    }

    /** 构造详情查询结果，与真实SQL映射测试分开验证DTO转换 */
    private ReservationDetailRow detailRow(ReservationStatus status) {
        var row = new ReservationDetailRow();
        row.setId(1001L);
        row.setSessionId(100L);
        row.setActivityId(20L);
        row.setActivityTitle("周末城市摄影");
        row.setVenueName("城市文化中心");
        row.setCity("测试城市");
        row.setDistrict("中心区");
        row.setAddress("测试路100号");
        row.setLocationDetail("二层203活动室");
        row.setStartTime(FIXED_NOW.plusDays(1));
        row.setEndTime(FIXED_NOW.plusDays(1).plusHours(2));
        row.setStatus(status);
        row.setReservedAt(FIXED_NOW.minusDays(1));
        row.setCancelledAt(status == ReservationStatus.CANCELLED ? FIXED_NOW : null);
        return row;
    }

    private void stubEligibleReservation(ActivitySession session) {
        when(activitySessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(activitySessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        when(activityMapper.selectByIdForShare(10L))
                .thenReturn(activity(ActivityStatus.PUBLISHED));
    }

    private void stubCancellableReservation(
            ReservationOrder order,
            ActivitySession session
    ) {
        when(reservationOrderMapper.selectById(order.getId())).thenReturn(order);
        when(activitySessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity(ActivityStatus.PUBLISHED));
        when(reservationOrderMapper.selectOwnedByIdForUpdate(
                1L,
                500L,
                100L
        )).thenReturn(order);
        when(activitySessionMapper.selectBySessionIdForUpdate(order.getSessionId()))
                .thenReturn(session);
    }

    @Test
    @DisplayName("存在候补队列时普通预约不能抢走释放的名额")
    void createReservation_shouldRejectQueueJumping_whenWaitlistExists() {
        stubEligibleReservation(session(1));
        when(waitlistEntryMapper.countWaitingBySessionId(100L)).thenReturn(1L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.createReservation(
                        1L,
                        new CreateReservationRequest(100L),
                        "0"
                )
        );

        assertEquals(
                ErrorCode.CONFLICT,
                exception.getErrorCode()
        );
        InOrder order = inOrder(
                activitySessionMapper,
                waitlistEntryMapper
        );
        order.verify(activitySessionMapper).selectBySessionIdForUpdate(100L);
        order.verify(waitlistEntryMapper).countWaitingBySessionId(100L);
        verify(
                activitySessionMapper,
                never()
        ).decrementRemainingCapacity(
                any(),
                any()
        );
        verify(
                reservationOrderMapper,
                never()
        ).insert(any(ReservationOrder.class));
    }

    private ReservationOrder reservationOrder(ReservationStatus status) {
        ReservationOrder order = new ReservationOrder();
        order.setId(500L);
        order.setUserId(1L);
        order.setSessionId(100L);
        order.setStatus(status);
        order.setReservedAt(FIXED_NOW.minusDays(1));
        order.setCreatedAt(FIXED_NOW.minusDays(1));
        order.setUpdatedAt(FIXED_NOW.minusDays(1));
        return order;
    }

    private Activity activity(ActivityStatus status) {
        Activity activity = new Activity();
        activity.setId(10L);
        activity.setStatus(status);
        return activity;
    }

    private ActivitySession session(int remainingCapacity) {
        ActivitySession session = new ActivitySession();
        session.setId(100L);
        session.setActivityId(10L);
        session.setStartTime(FIXED_NOW.plusHours(8));
        session.setEndTime(FIXED_NOW.plusHours(10));
        session.setBookingStartTime(FIXED_NOW.minusDays(1));
        session.setBookingEndTime(FIXED_NOW.plusHours(7));
        session.setCapacity(10);
        session.setRemainingCapacity(remainingCapacity);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        return session;
    }
}
