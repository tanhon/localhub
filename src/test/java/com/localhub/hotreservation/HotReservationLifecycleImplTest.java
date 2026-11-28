package com.localhub.hotreservation;

import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotReservationCache;
import com.localhub.hotreservation.service.impl.HotReservationLifecycleImpl;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.mockito.Mockito.*;

class HotReservationLifecycleImplTest {
    private final HotReservationMapper mapper = mock(HotReservationMapper.class);
    private final ActivitySessionMapper sessions = mock(ActivitySessionMapper.class);
    private final WaitlistEntryMapper waitlists = mock(WaitlistEntryMapper.class);
    private final HotReservationCache cache = mock(HotReservationCache.class);
    private final HotCommandLog log = mock(HotCommandLog.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionStatus transaction = mock(TransactionStatus.class);
    private final HotReservationProperties config = new HotReservationProperties();
    private final HotReservationLifecycleImpl lifecycle = new HotReservationLifecycleImpl(
            mapper, mock(ActivityMapper.class), sessions, waitlists,
            cache, log, config, Clock.systemUTC(), manager);

    @BeforeEach
    void setup() {
        config.setEnabled(true);
        when(manager.getTransaction(any())).thenReturn(transaction);
        when(sessions.selectActivityIdBySessionId(7L)).thenReturn(2L);
        when(sessions.selectBySessionIdForUpdate(7L)).thenReturn(new ActivitySession());
    }

    @Test
    void retirementCommitsRecheckBeforeExternalDeletionAndFinalizesAfterIt() {
        HotState retiring = state("RETIRING");
        when(mapper.selectMaintenanceSessionIds(any())).thenReturn(List.of(7L));
        when(mapper.selectState(7L)).thenReturn(retiring);
        when(mapper.selectStateForUpdate(7L)).thenReturn(retiring);
        doThrow(new IllegalStateException("Stream unavailable")).doNothing().when(log).delete(7L);

        lifecycle.tick();
        verify(mapper, never()).completeRetirement(7L);
        verifyNoInteractions(cache);
        clearInvocations(manager, mapper, log);

        lifecycle.tick();
        var ordered = inOrder(manager, mapper, cache, log);
        ordered.verify(mapper).selectStateForUpdate(7L);
        ordered.verify(manager).commit(transaction);
        ordered.verify(log).delete(7L);
        ordered.verify(cache).remove(7L);
        ordered.verify(mapper).selectStateForUpdate(7L);
        ordered.verify(mapper).finishResultsSync(7L, 2);
        ordered.verify(mapper).completeRetirement(7L);
        ordered.verify(manager).commit(transaction);
    }

    @Test
    void inactiveAttachmentIsClosedAfterItsRecheckTransaction() {
        Runnable old = mock(Runnable.class);
        when(log.attachedSessionIds()).thenReturn(Set.of(7L));
        when(mapper.selectState(7L)).thenReturn(state("DISABLED"));
        when(log.detach(7L)).thenReturn(old);

        lifecycle.tick();
        var ordered = inOrder(mapper, log, manager, old);
        ordered.verify(mapper).selectState(7L);
        ordered.verify(log).detach(7L);
        ordered.verify(manager).commit(transaction);
        ordered.verify(old).run();
        verify(log, never()).delete(anyLong());
    }

    @Test
    void failedSubscriptionIsRebuiltAndOnlyOldHandleCloses() {
        Runnable old = mock(Runnable.class);
        HotState state = state("INITIALIZING");
        when(mapper.selectMaintenanceSessionIds(any())).thenReturn(List.of(7L));
        when(mapper.selectState(7L)).thenReturn(state);
        when(mapper.selectStateForUpdate(7L)).thenReturn(state, state("READY"));
        when(log.needsReattach(7L, 2)).thenReturn(true, false);
        when(log.detach(7L)).thenReturn(old);

        lifecycle.tick();
        var ordered = inOrder(log, manager, old);
        ordered.verify(log).detach(7L);
        ordered.verify(log).ensure(7L, 2);
        ordered.verify(manager).commit(transaction);
        ordered.verify(old).run();
    }

    @Test
    void maintenancePublishesOnlyTheClaimedRedisBucketAndIncludesGeneration() {
        when(mapper.selectMaintenanceSessionIds(any())).thenReturn(List.of(7L));
        when(mapper.selectState(7L)).thenReturn(state("READY"));
        when(cache.healthy(7)).thenReturn(true);
        when(cache.claimMaintain(7L, 2)).thenReturn(42L, null);
        when(waitlists.countWaitingBySessionId(7L)).thenReturn(1L);
        var session = new ActivitySession();
        session.setRemainingCapacity(1);
        session.setBookingEndTime(LocalDateTime.now(Clock.systemUTC()).plusHours(1));
        session.setStartTime(session.getBookingEndTime().plusHours(1));
        when(sessions.selectById(7L)).thenReturn(session);

        lifecycle.tick();
        lifecycle.tick();
        String id = UUID.nameUUIDFromBytes("7:maintain:2:42".getBytes(StandardCharsets.UTF_8)).toString();
        verify(log).publish(argThat(command -> command.type() == HotCommand.Kind.MAINTAIN
                && command.requestId().equals(id) && command.generation() == 2));
    }

    private HotState state(String phase) {
        return new HotState(7, phase, 2, 5, 9, null, 0);
    }
}
