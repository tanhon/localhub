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
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 单次转正的业务行为测试，不连接数据库，不验证真实事务回滚
 */
@ExtendWith(MockitoExtension.class)
class WaitlistAllocationServiceImplTest {

    // 固定时间
    private  static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-19T10:00:00Z"),
            ZoneOffset.UTC
    );

    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    @Mock
    private ActivitySessionMapper sessionMapper;

    @Mock
    private ActivityMapper activityMapper;

    @Mock
    private WaitlistEntryMapper waitlistMapper;

    @Mock
    private ReservationOrderMapper orderMapper;

    @Mock
    private AppUserMapper users;

    @Mock
    private OutboxEventService outboxEventService;

    private WaitlistAllocationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WaitlistAllocationServiceImpl(
                sessionMapper,
                activityMapper,
                waitlistMapper,
                orderMapper,
                users,
                outboxEventService,
                CLOCK
        );
    }

    @Test
    void allocateOne_shouldCreateOrderAndMarkSuccess() {
        // 准备：场次可以预约，有一个名额，并且存在候补队列
        prepareAvailableScene();
        when(waitlistMapper.markSuccess(
                200L,
                100L,
                300L,
                NOW
        )).thenReturn(1);

        // 执行
        boolean allocated = service.allocateOne(100L);

        // 验证：结果成功，关键数据库操作按顺序发生
        assertTrue(allocated);

         ArgumentCaptor<ReservationOrder> orderCaptor =
                 ArgumentCaptor.forClass(ReservationOrder.class);

         InOrder calls = inOrder(
                 sessionMapper,
                 orderMapper,
                 waitlistMapper,
                 outboxEventService
         );

         calls.verify(sessionMapper)
                 .selectBySessionIdForUpdate(100L);

         calls.verify(sessionMapper)
                 .decrementRemainingCapacity(
                 100L,
                 NOW
         );

         calls.verify(orderMapper)
                 .insert(orderCaptor.capture());

         calls.verify(waitlistMapper)
                 .markSuccess(
                 200L,
                 100L,
                 300L,
                 NOW
         );

         calls.verify(outboxEventService)
                 .recordWaitlistSuccess(
                 30L,
                 200L,
                 300L,
                 "城市摄影活动"
         );

         // 检查实际交给Mapper保存的订单，而不只是检查返回值
        ReservationOrder savedOrder = orderCaptor.getValue();

        assertAll(
                () -> assertEquals(
                        30L,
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
                        NOW,
                        savedOrder.getReservedAt()
                )
        );

    }

    @Test
    void allocateOne_shouldThrow_whenMarkSuccessFails() {
        // 准备：扣减和插入成功，但候补更新时失败
        prepareAvailableScene();
        when(waitlistMapper.markSuccess(
                200L,
                100L,
                300L,
                NOW
        )).thenReturn(0);

        // 执行并检查异常
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        // 验证失败确实发生在候补更新阶段
        assertEquals(
                ErrorCode.CONFLICT,
                exception.getErrorCode()
        );

        verify(orderMapper).insert(any(ReservationOrder.class));
        verify(waitlistMapper).markSuccess(
                200L,
                100L,
                300L,
                NOW
        );
        verifyNoInteractions(outboxEventService);

    }

    @Test
    void allocateOne_shouldPropagateOutboxFailure() {
        prepareAvailableScene();
        when(waitlistMapper.markSuccess(
                200L,
                100L,
                300L,
                NOW
        )).thenReturn(1);
        var failure = new BusinessException(
                ErrorCode.INTERNAL_SERVER_ERROR,
                "事件保存失败"
        );
        doThrow(failure).when(outboxEventService)
                .recordWaitlistSuccess(
                30L,
                200L,
                300L,
                "城市摄影活动"
        );

        var thrown = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        assertSame(
                failure,
                thrown
        );
        // 单元测试只验证异常没有被吞掉，真实回滚另由MySQL集成测试验证
        var calls = inOrder(
                orderMapper,
                waitlistMapper,
                outboxEventService
        );
        calls.verify(orderMapper).insert(any(ReservationOrder.class));
        calls.verify(waitlistMapper).markSuccess(
                200L,
                100L,
                300L,
                NOW
        );
        calls.verify(outboxEventService).recordWaitlistSuccess(
                30L,
                200L,
                300L,
                "城市摄影活动"
        );
    }




    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void allocateOne_shouldRejectInvalidSessionId(Long sessionId) {
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(sessionId)
        );

        assertEquals(
                ErrorCode.BAD_REQUEST,
                exception.getErrorCode()
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                waitlistMapper,
                orderMapper
        );
    }

    @Test
    void allocateOne_shouldReturnFalse_whenSessionDoesNotExist() {
        assertFalse(service.allocateOne(100L));

        verify(sessionMapper).selectActivityIdBySessionId(100L);
        verifyNoInteractions(
                activityMapper,
                waitlistMapper,
                orderMapper
        );
    }

    @Test
    void allocateOne_shouldReportMissingActivity() {
        ActivitySession session = new ActivitySession();
        session.setActivityId(10L);
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        assertEquals(
                ErrorCode.NOT_FOUND,
                exception.getErrorCode()
        );
        verifyNoInteractions(
                waitlistMapper,
                orderMapper
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "CANCELLED"})
    void allocateOne_shouldSkipUnpublishedActivity(ActivityStatus status) {
        stubReadableSession(
                status,
                1
        );

        assertFalse(service.allocateOne(100L));

        verifyNoInteractions(
                waitlistMapper,
                orderMapper
        );
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                anyLong(),
                any()
        );
    }

    @Test
    void allocateOne_shouldSkipFullSession() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                0
        );

        assertFalse(service.allocateOne(100L));

        verifyNoInteractions(
                waitlistMapper,
                orderMapper
        );
    }

    @Test
    void allocateOne_shouldSkipEmptyQueue() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );

        assertFalse(service.allocateOne(100L));

        verifyNoInteractions(orderMapper);
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                anyLong(),
                any()
        );
    }

    @ParameterizedTest
    @CsvSource({"1, 2", "-2, 0", "-2, -1"})
    void allocateOne_shouldRejectOutsideBookingWindow(
            int beginHours,
            int endHours
    ) {
        ActivitySession session = stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        session.setBookingStartTime(NOW.plusHours(beginHours));
        session.setBookingEndTime(NOW.plusHours(endHours));

        assertFalse(service.allocateOne(100L));
        verifyNoInteractions(waitlistMapper, users);

        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                anyLong(),
                any()
        );
        verify(
                orderMapper,
                never()
        ).insert(any(ReservationOrder.class));
        verify(
                waitlistMapper,
                never()
        ).markSuccess(
                anyLong(),
                anyLong(),
                anyLong(),
                any()
        );
    }

    @Test
    void allocateOne_shouldFailWaitingEntryWhenUserAlreadyHasReservation() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        stubWaitingEntry();
        when(orderMapper.countConfirmedByUserIdAndSessionId(
                30L,
                100L
        )).thenReturn(1L);

        assertFalse(service.allocateOne(100L));
        verify(waitlistMapper).markFailed(200L, 100L, "已有有效预约，候补自动终止", NOW);
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                anyLong(),
                any()
        );
        verify(
                orderMapper,
                never()
        ).insert(any(ReservationOrder.class));
    }

    @Test
    void allocateOne_shouldStopAfterTwentyInvalidHeads() {
        stubReadableSession(ActivityStatus.PUBLISHED, 1);
        var entry = new WaitlistEntry();
        entry.setId(200L);
        entry.setUserId(30L);
        when(waitlistMapper.selectFirstWaitingForUpdate(100L)).thenReturn(entry);
        when(users.selectEnabledAuthVersionForShare(30L)).thenReturn(null);

        assertFalse(service.allocateOne(100L));
        verify(waitlistMapper, times(20)).selectFirstWaitingForUpdate(100L);
        verify(waitlistMapper, times(20)).markFailed(200L, 100L, "账号已禁用，无法候补转正", NOW);
        verifyNoInteractions(orderMapper, outboxEventService);
    }

    @Test
    void allocateOne_shouldThrow_whenCapacityDeductionFails() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        stubWaitingEntry();

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        assertEquals(
                ErrorCode.CONFLICT,
                exception.getErrorCode()
        );
        verify(
                orderMapper,
                never()
        ).insert(any(ReservationOrder.class));
        verify(
                waitlistMapper,
                never()
        ).markSuccess(
                anyLong(),
                anyLong(),
                anyLong(),
                any()
        );
    }

    @Test
    void allocateOne_shouldThrow_whenOrderInsertReturnsZero() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        stubWaitingEntry();
        when(sessionMapper.decrementRemainingCapacity(
                100L,
                NOW
        )).thenReturn(1);
        doReturn(0).when(orderMapper).insert(any(ReservationOrder.class));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        assertEquals(
                ErrorCode.INTERNAL_SERVER_ERROR,
                exception.getErrorCode()
        );
        verify(
                waitlistMapper,
                never()
        ).markSuccess(
                anyLong(),
                anyLong(),
                anyLong(),
                any()
        );
    }

    @Test
    void allocateOne_shouldThrow_whenGeneratedOrderIdIsMissing() {
        stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        stubWaitingEntry();
        when(sessionMapper.decrementRemainingCapacity(
                100L,
                NOW
        )).thenReturn(1);
        doReturn(1).when(orderMapper).insert(any(ReservationOrder.class));

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.allocateOne(100L)
        );

        assertEquals(
                ErrorCode.INTERNAL_SERVER_ERROR,
                exception.getErrorCode()
        );
        verify(
                waitlistMapper,
                never()
        ).markSuccess(
                anyLong(),
                anyLong(),
                anyLong(),
                any()
        );
    }

    @Test
    void allocateOne_shouldAllowExactBookingStart() {
        ActivitySession session = prepareAvailableScene();
        session.setBookingStartTime(NOW);
        when(waitlistMapper.markSuccess(
                200L,
                100L,
                300L,
                NOW
        )).thenReturn(1);

        assertTrue(service.allocateOne(100L));
    }

    /**
     * 准备读取场次和活动的结果，不提前模拟尚未发生的写操作
     */
    private ActivitySession stubReadableSession(
            ActivityStatus status,
            int remainingCapacity
    ) {
        ActivitySession session = new ActivitySession();
        session.setId(100L);
        session.setActivityId(10L);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setCapacity(1);
        session.setRemainingCapacity(remainingCapacity);
        session.setBookingStartTime(NOW.minusHours(1));
        session.setBookingEndTime(NOW.plusHours(1));
        session.setStartTime(NOW.plusHours(4));

        Activity activity = new Activity();
        activity.setId(10L);
        activity.setId(10L);
        activity.setStatus(status);
        activity.setTitle("城市摄影活动");

        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity);
        return session;
    }

    /**
     * 为经过场次检查的用例准备队首候补
     */
    private void stubWaitingEntry() {
        WaitlistEntry entry = new WaitlistEntry();
        entry.setId(200L);
        entry.setUserId(30L);
        entry.setSessionId(100L);
        entry.setStatus(WaitlistStatus.WAITING);
        entry.setJoinedAt(NOW.minusMinutes(10));

        when(waitlistMapper.selectFirstWaitingForUpdate(100L))
                .thenReturn(entry, (WaitlistEntry) null);
        when(users.selectEnabledAuthVersionForShare(30L)).thenReturn(0L);
    }

    /**
     * 模拟能执行到订单插入阶段的场景，最终候补更新结果由各测试指定
     */
    private ActivitySession prepareAvailableScene() {
        ActivitySession session = stubReadableSession(
                ActivityStatus.PUBLISHED,
                1
        );
        stubWaitingEntry();
        when(orderMapper.countConfirmedByUserIdAndSessionId(
                30L,
                100L
        ))
                .thenReturn(0L);

        when(sessionMapper.decrementRemainingCapacity(
                100L,
                NOW
        ))
                .thenReturn(1);

        // 模拟数据库插入成功，并回填订单主键
        when(orderMapper.insert(any(ReservationOrder.class)))
                .thenAnswer(invocation -> {
                    ReservationOrder order = invocation.getArgument(0);
                    order.setId(300L);
                    return 1;
                });
        return session;
    }



}
