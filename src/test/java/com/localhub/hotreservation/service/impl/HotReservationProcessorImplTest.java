package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HotReservationProcessorImplTest {
    private final HotReservationMapper mapper = mock(HotReservationMapper.class);
    private final ActivityMapper activities = mock(ActivityMapper.class);
    private final AppUserMapper users = mock(AppUserMapper.class);
    private final ActivitySessionMapper sessions = mock(ActivitySessionMapper.class);
    private final ReservationOrderMapper orders = mock(ReservationOrderMapper.class);
    private final WaitlistEntryMapper waitlists = mock(WaitlistEntryMapper.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC);
    private final HotCommandExecutor executor =
            new HotCommandExecutor(users, sessions, orders, waitlists, mock(OutboxEventService.class), clock);
    private final HotReservationProcessorImpl processor = new HotReservationProcessorImpl(
            mapper, activities, sessions, waitlists,
            executor,
            clock, manager);

    HotReservationProcessorImplTest() {
        when(manager.getTransaction(any())).thenReturn(transaction);
    }

    @Test
    void skipOnlyAdvancesCurrentFenceAndNewOffset() {
        when(mapper.selectStateForUpdate(7L)).thenReturn(state(HotSessionPhase.READY, 6));
        assertFalse(processor.skipCorrupt(7, 6, 3));
        assertThrows(HotConsumerFencedException.class, () -> processor.skipCorrupt(7, 7, 2));
        assertTrue(processor.skipCorrupt(7, 7, 3));
        verify(mapper).updateProcessedOffset(7, 7);
        verify(mapper, never()).insertResult(any());
    }

    @ParameterizedTest
    @EnumSource(value = HotSessionPhase.class, names = {"DISABLED", "RETIRING", "RETIRED"})
    void inactiveSessionRejectsClaimsAndLateProcessing(HotSessionPhase phase) {
        session(phase);
        assertNull(processor.claim(7L, 1L));
        assertThrows(HotConsumerFencedException.class, () -> processor.skipCorrupt(7, 7, 3));
        assertThrows(HotConsumerFencedException.class,
                () -> processor.process(command(HotCommand.Kind.RESERVE, null), 7, clock.millis(), 3));
        verify(mapper, never()).incrementConsumerFence(anyLong());
        verify(mapper, never()).updateProcessedOffset(anyLong(), anyLong());
        verify(mapper, never()).insertResult(any());
    }

    @Test
    void claimRefusesMissingOrDifferentGeneration() {
        assertNull(processor.claim(7L, 1L));
        when(mapper.selectStateForUpdate(7L)).thenReturn(state(HotSessionPhase.READY, 6));
        assertNull(processor.claim(7L, 2L));
        verify(mapper, never()).incrementConsumerFence(anyLong());
    }

    @Test
    void failedCapacityReleaseRollsBackWithoutAdvancingOffset() {
        session(HotSessionPhase.READY);
        HotCommand command = command(HotCommand.Kind.CANCEL_RESERVATION, 13L);
        when(orders.cancelConfirmed(13L, 9L, 7L, LocalDateTime.now(clock))).thenReturn(1);
        var failure = assertThrows(IllegalStateException.class, () -> processor.process(command, 7, clock.millis(), 3));
        assertTrue(failure.getMessage().contains("orderId=13"));
        verify(manager).rollback(transaction);
        verify(mapper, never()).updateProcessedOffset(anyLong(), anyLong());
        verify(mapper, never()).insertResult(any());
    }

    @Test
    void hotMaintenanceSkipsDisabledAndAlreadyBookedHeads() {
        session(HotSessionPhase.READY);
        var now = LocalDateTime.now(clock);
        when(sessions.selectRemainingCapacity(7L)).thenReturn(1, 0);
        when(waitlists.selectFirstWaitingForUpdate(7L)).thenReturn(waiting(21, 10), waiting(22, 11), waiting(23, 12));
        when(users.selectEnabledAuthVersionForShare(10L)).thenReturn(null);
        when(users.selectEnabledAuthVersionForShare(11L)).thenReturn(0L);
        when(users.selectEnabledAuthVersionForShare(12L)).thenReturn(0L);
        when(orders.countConfirmedByUserIdAndSessionId(11L, 7L)).thenReturn(1L);
        when(sessions.decrementRemainingCapacityForHotCommand(7L)).thenReturn(1);
        when(orders.insert(any(ReservationOrder.class))).thenAnswer(call -> {
            call.<ReservationOrder>getArgument(0).setId(99L);
            return 1;
        });
        when(waitlists.markSuccess(23L, 7L, 99L, now)).thenReturn(1);

        executor.maintain(activities.selectByIdForShare(2L), sessions.selectBySessionIdForUpdate(7L), now);

        verify(waitlists).markFailed(21L, 7L, "账号已禁用，无法候补转正", now);
        verify(waitlists).markFailed(22L, 7L, "已有有效预约，候补自动终止", now);
        verify(waitlists).markSuccess(23L, 7L, 99L, now);
        verify(sessions).decrementRemainingCapacityForHotCommand(7L);
        verify(orders).insert(argThat((ReservationOrder order) -> order.getUserId().equals(12L)));
    }

    private static WaitlistEntry waiting(long id, long userId) {
        var entry = new WaitlistEntry();
        entry.setId(id);
        entry.setUserId(userId);
        return entry;
    }

    @Test
    void associatedCorruptCommandWritesSettlingResultWithoutBusinessWrites() {
        session(HotSessionPhase.READY);
        HotCommand command = command(HotCommand.Kind.RESERVE, null);
        processor.failCorrupt(command, 7, 3);
        verify(mapper).insertResult(argThat(result -> result.requestId().equals(command.requestId())
                && result.status().equals("FAILED") && result.generation() == 1 && result.streamOffset() == 7));
        verify(mapper).updateProcessedOffset(7, 7);
        verifyNoInteractions(orders);
    }

    private HotState state(HotSessionPhase phase, long offset) {
        return new HotState(7, phase, 1, 3, offset, null, 0);
    }

    private HotCommand command(HotCommand.Kind kind, Long target) {
        return new HotCommand(7, UUID.randomUUID().toString(), 9, 0L, kind, target, 1, clock.millis(), clock.millis() + 5000);
    }

    private void session(HotSessionPhase phase) {
        when(mapper.selectStateForUpdate(7L)).thenReturn(state(phase, 6));
        when(sessions.selectActivityIdBySessionId(7L)).thenReturn(2L);
        Activity activity = new Activity();
        activity.setStatus(ActivityStatus.PUBLISHED);
        when(activities.selectByIdForShare(2L)).thenReturn(activity);
        ActivitySession session = new ActivitySession();
        session.setId(7L);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setBookingStartTime(LocalDateTime.now(clock).minusHours(1));
        session.setBookingEndTime(LocalDateTime.now(clock).plusHours(1));
        session.setStartTime(LocalDateTime.now(clock).plusHours(2));
        when(sessions.selectBySessionIdForUpdate(7L)).thenReturn(session);
        when(users.selectEnabledAuthVersionForShare(9L)).thenReturn(0L);
    }
}
