package com.localhub.waitlist.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WaitlistMaintenanceServiceImplTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-14T10:00:00Z"),
            ZoneOffset.UTC
    );
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    @Mock private ActivitySessionMapper sessionMapper;
    @Mock private ActivityMapper activityMapper;
    @Mock private WaitlistEntryMapper waitlistMapper;
    private WaitlistMaintenanceServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WaitlistMaintenanceServiceImpl(
                sessionMapper,
                activityMapper,
                waitlistMapper,
                CLOCK
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void settleSession_shouldRejectInvalidId(Long id) {
        assertEquals(
                ErrorCode.BAD_REQUEST,
                assertThrows(
                        BusinessException.class,
                        () -> service.settleSession(id)
                ).getErrorCode()
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                waitlistMapper
        );
    }

    @Test
    void settleSession_shouldSkipDeletedScanTarget() {
        assertEquals(
                0,
                service.settleSession(100L)
        );
        verifyNoInteractions(
                activityMapper,
                waitlistMapper
        );
    }

    @Test
    void settleSession_shouldReportMissingActivityWithoutFailingUsers() {
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        assertEquals(
                ErrorCode.NOT_FOUND,
                assertThrows(
                        BusinessException.class,
                        () -> service.settleSession(100L)
                ).getErrorCode()
        );
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void settleSession_shouldFailCancelledActivityBeforeCheckingDeadline() {
        var session = session();
        session.setBookingEndTime(NOW);
        stub(
                session,
                ActivityStatus.CANCELLED
        );
        when(waitlistMapper.failWaitingBatch(
                100L,
                "活动已取消",
                NOW,
                500
        )).thenReturn(2);
        assertEquals(
                2,
                service.settleSession(100L)
        );
        verify(
                waitlistMapper,
                never()
        ).expireWaitingBatch(
                any(),
                any(),
                anyInt()
        );
        verifyNoCapacityChange();
    }

    @Test
    void settleSession_shouldFailCancelledSession() {
        var session = session();
        session.setStatus(ActivitySessionStatus.CANCELLED);
        stub(
                session,
                ActivityStatus.PUBLISHED
        );
        when(waitlistMapper.failWaitingBatch(
                100L,
                "场次已取消",
                NOW,
                500
        )).thenReturn(1);
        assertEquals(
                1,
                service.settleSession(100L)
        );
        verify(
                waitlistMapper,
                never()
        ).expireWaitingBatch(
                any(),
                any(),
                anyInt()
        );
        verifyNoCapacityChange();
    }

    @Test
    void settleSession_shouldKeepWaitingWhileCancellationMayRollback() {
        var session = session();
        session.setStatus(ActivitySessionStatus.CANCELLING);
        session.setBookingEndTime(NOW);
        stub(
                session,
                ActivityStatus.PUBLISHED
        );
        assertEquals(
                0,
                service.settleSession(100L)
        );
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void settleSession_shouldSkipUnexpectedUnpublishedActivity() {
        stub(
                session(),
                ActivityStatus.DRAFT
        );
        assertEquals(
                0,
                service.settleSession(100L)
        );
        verifyNoInteractions(waitlistMapper);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void settleSession_shouldExpireAtOrAfterDeadline(int minutes) {
        var session = session();
        session.setBookingEndTime(NOW.plusMinutes(minutes));
        stub(
                session,
                ActivityStatus.PUBLISHED
        );
        when(waitlistMapper.expireWaitingBatch(
                100L,
                NOW,
                500
        )).thenReturn(3);
        assertEquals(
                3,
                service.settleSession(100L)
        );
        var order = inOrder(
                sessionMapper,
                activityMapper,
                waitlistMapper
        );
        order.verify(activityMapper).selectByIdForShare(10L);
        order.verify(sessionMapper).selectBySessionIdForUpdate(100L);
        order.verify(waitlistMapper).expireWaitingBatch(
                100L,
                NOW,
                500
        );
        verify(
                waitlistMapper,
                never()
        ).failWaitingBatch(
                any(),
                any(),
                any(),
                anyInt()
        );
        verifyNoCapacityChange();
    }

    @Test
    void settleSession_shouldExpireIfSessionAlreadyStarted() {
        var session = session();
        session.setStartTime(NOW);
        stub(
                session,
                ActivityStatus.PUBLISHED
        );
        when(waitlistMapper.expireWaitingBatch(
                100L,
                NOW,
                500
        )).thenReturn(1);
        assertEquals(
                1,
                service.settleSession(100L)
        );
    }

    @Test
    void settleSession_shouldRecheckDeadlineAndSkipStillEligibleSession() {
        stub(
                session(),
                ActivityStatus.PUBLISHED
        );
        assertEquals(
                0,
                service.settleSession(100L)
        );
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void settleSession_shouldPropagateTemporaryStorageFailureWithoutMarkingFailed() {
        var session = session();
        session.setBookingEndTime(NOW);
        stub(
                session,
                ActivityStatus.PUBLISHED
        );
        var failure = new DataAccessResourceFailureException("temporary database timeout");
        when(waitlistMapper.expireWaitingBatch(
                100L,
                NOW,
                500
        )).thenThrow(failure);
        assertSame(
                failure,
                assertThrows(
                        DataAccessResourceFailureException.class,
                        () -> service.settleSession(100L)
                )
        );
        verify(
                waitlistMapper,
                never()
        ).failWaitingBatch(
                any(),
                any(),
                any(),
                anyInt()
        );
        verifyNoCapacityChange();
    }

    private void verifyNoCapacityChange() {
        verify(
                sessionMapper,
                never()
        ).incrementRemainingCapacity(
                any(),
                any()
        );
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                any(),
                any()
        );
    }

    private void stub(
            ActivitySession session,
            ActivityStatus status
    ) {
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        var activity = new Activity();
        activity.setStatus(status);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity);
    }

    private ActivitySession session() {
        var session = new ActivitySession();
        session.setId(100L);
        session.setActivityId(10L);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setBookingEndTime(NOW.plusDays(1));
        session.setStartTime(NOW.plusDays(2));
        return session;
    }
}
