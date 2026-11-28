package com.localhub.hotreservation;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.impl.HotReservationProcessorImpl;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    private final HotReservationProcessorImpl processor = new HotReservationProcessorImpl(
            mapper, activities, users, sessions, orders, waitlists, mock(OutboxEventService.class), clock, manager);

    HotReservationProcessorImplTest() {
        when(manager.getTransaction(any())).thenReturn(transaction);
    }

    @Test
    void skipOnlyAdvancesCurrentFenceAndNewOffset() {
        when(mapper.selectStateForUpdate(7L)).thenReturn(state("READY", 6));
        assertFalse(processor.skipCorrupt(7, 6, 3));
        assertThrows(HotConsumerFencedException.class, () -> processor.skipCorrupt(7, 7, 2));
        assertTrue(processor.skipCorrupt(7, 7, 3));
        verify(mapper).updateProcessedOffset(7, 7);
        verify(mapper, never()).insertResult(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISABLED", "RETIRING", "RETIRED"})
    void inactiveSessionRejectsClaimsAndLateProcessing(String phase) {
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
        when(mapper.selectStateForUpdate(7L)).thenReturn(state("READY", 6));
        assertNull(processor.claim(7L, 2L));
        verify(mapper, never()).incrementConsumerFence(anyLong());
    }

    @Test
    void failedCapacityReleaseRollsBackWithoutAdvancingOffset() {
        session("READY");
        HotCommand command = command(HotCommand.Kind.CANCEL_RESERVATION, 13L);
        when(orders.cancelConfirmed(13L, 9L, 7L, LocalDateTime.now(clock))).thenReturn(1);
        var failure = assertThrows(IllegalStateException.class, () -> processor.process(command, 7, clock.millis(), 3));
        assertTrue(failure.getMessage().contains("orderId=13"));
        verify(manager).rollback(transaction);
        verify(mapper, never()).updateProcessedOffset(anyLong(), anyLong());
        verify(mapper, never()).insertResult(any());
    }

    @Test
    void associatedCorruptCommandWritesSettlingResultWithoutBusinessWrites() {
        session("READY");
        HotCommand command = command(HotCommand.Kind.RESERVE, null);
        processor.failCorrupt(command, 7, 3);
        verify(mapper).insertResult(argThat(result -> result.requestId().equals(command.requestId())
                && result.status().equals("FAILED") && result.generation() == 1 && result.streamOffset() == 7));
        verify(mapper).updateProcessedOffset(7, 7);
        verifyNoInteractions(orders);
    }

    private HotState state(String phase, long offset) {
        return new HotState(7, phase, 1, 3, offset, null, 0);
    }

    private HotCommand command(HotCommand.Kind kind, Long target) {
        return new HotCommand(7, UUID.randomUUID().toString(), 9, 0L, kind, target, 1, clock.millis(), clock.millis() + 5000);
    }

    private void session(String phase) {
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
