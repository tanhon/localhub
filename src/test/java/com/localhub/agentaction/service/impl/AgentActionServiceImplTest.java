package com.localhub.agentaction.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.agentaction.domain.AgentAction;
import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.domain.AgentActionType;
import com.localhub.agentaction.dto.AgentActionCard;
import com.localhub.agentaction.dto.AgentActionError;
import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.dto.AgentActionResult;
import com.localhub.agentaction.dto.PrepareAgentActionRequest;
import com.localhub.agentaction.mapper.AgentActionMapper;
import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.exception.HotAdmissionRejectedException;
import com.localhub.hotreservation.service.HotReservationService;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.reservation.service.ReservationService;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import static com.localhub.agentaction.domain.AgentActionStatus.EXECUTING;
import static com.localhub.agentaction.domain.AgentActionStatus.EXPIRED;
import static com.localhub.agentaction.domain.AgentActionStatus.FAILED;
import static com.localhub.agentaction.domain.AgentActionStatus.PENDING;
import static com.localhub.agentaction.domain.AgentActionStatus.REJECTED;
import static com.localhub.agentaction.domain.AgentActionStatus.SUCCEEDED;
import static com.localhub.agentaction.domain.AgentActionStatus.UNKNOWN;
import static com.localhub.agentaction.domain.AgentActionType.CANCEL_RESERVATION;
import static com.localhub.agentaction.domain.AgentActionType.CANCEL_WAITLIST;
import static com.localhub.agentaction.domain.AgentActionType.JOIN_WAITLIST;
import static com.localhub.agentaction.domain.AgentActionType.RESERVE;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Agent 操作账本业务")
class AgentActionServiceImplTest {

    private static final long USER_ID = 9L;
    private static final long SESSION_ID = 100L;
    private static final long ACTIVITY_ID = 20L;
    private static final long VENUE_ID = 30L;
    private static final long TTL_SECONDS = 420L;
    private static final int LOW_CAPACITY_THRESHOLD = 5;
    private static final String REQUEST_ID = "request-42";
    private static final String ACTION_ID = "589a6888-06fe-47a0-b554-c0761fd9d121";
    private static final String HOT_REQUEST_ID = "34ad2aed-612e-45fa-b342-24543fa021cd";
    private static final String AUTH_VERSION = "7";
    private static final long RESERVATION_ID = 88L;
    private static final long WAITLIST_ENTRY_ID = 89L;
    private static final Instant NOW = Instant.parse("2026-12-02T02:00:00.123456789Z");
    private static final Instant STORED_NOW = NOW.truncatedTo(ChronoUnit.MILLIS);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneId.of("Asia/Shanghai"));
    private static final LocalDateTime BUSINESS_NOW = LocalDateTime.now(CLOCK);
    private static final LocalDateTime UPDATED_AT = utc(STORED_NOW);
    private static final Instant HOT_CONFIRMED_AT = STORED_NOW.minusSeconds(10);
    private static final PrepareAgentActionRequest RESERVE_REQUEST = request(RESERVE);
    private static final CreateReservationRequest RESERVATION_REQUEST = new CreateReservationRequest(SESSION_ID);
    private static final CreateWaitlistRequest WAITLIST_REQUEST = new CreateWaitlistRequest(SESSION_ID);

    @Mock
    private AgentActionMapper actions;
    @Mock
    private ActivitySessionMapper sessions;
    @Mock
    private ActivityMapper activities;
    @Mock
    private VenueMapper venues;
    @Mock
    private ReservationOrderMapper reservations;
    @Mock
    private WaitlistEntryMapper waitlist;
    @Mock
    private ReservationService reservationService;
    @Mock
    private WaitlistService waitlistService;
    @Mock
    private HotReservationService hotReservationService;
    @Mock
    private AccountWriteGuard accountWriteGuard;
    @Mock
    private PlatformTransactionManager transactions;
    @Mock
    private TransactionStatus transaction;
    @Mock
    private TransactionStatus failureTransaction;

    private final JsonMapper json = JsonMapper.builder().build();
    private AgentActionServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AgentActionServiceImpl(actions, sessions, activities, venues,
                reservations, waitlist, reservationService, waitlistService, hotReservationService, accountWriteGuard,
                json, CLOCK, transactions, TTL_SECONDS, LOW_CAPACITY_THRESHOLD);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionType.class, names = {"CANCEL_RESERVATION", "CANCEL_WAITLIST"})
    void prepareRejectsCancellationWithoutTargetId(AgentActionType type) {
        var request = new PrepareAgentActionRequest(REQUEST_ID, type, SESSION_ID, null);

        var error = assertThrows(BusinessException.class, () -> service.prepare(USER_ID, request));

        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
        assertEquals("取消操作必须提供目标记录ID", error.getMessage());
        verifyNoInteractions(actions, sessions, transactions);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void prepareSupportsCancelReservation(boolean hot) {
        var request = new PrepareAgentActionRequest(REQUEST_ID, CANCEL_RESERVATION, SESSION_ID, RESERVATION_ID);
        existingSession(2);
        existingActivity(ActivityStatus.PUBLISHED);
        when(sessions.isHotSession(SESSION_ID)).thenReturn(hot);
        existingReservation();
        existingVenue();
        writeTransaction();
        when(actions.insert(any(AgentAction.class))).thenReturn(1);

        AgentActionResponse response = service.prepare(USER_ID, request);

        assertEquals(AgentActionType.CANCEL_RESERVATION, response.actionType());
        assertEquals(RESERVATION_ID, response.targetId());
        assertEquals(PENDING, response.status());
        assertEquals(hot ? "准备取消预约，确认后名额将释放，结果可能需要稍等片刻。"
                : "准备取消预约，确认后名额将释放。", response.card().summary());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void prepareSupportsCancelWaitlist(boolean hot) {
        var request = new PrepareAgentActionRequest(REQUEST_ID, CANCEL_WAITLIST, SESSION_ID, WAITLIST_ENTRY_ID);
        var entry = new WaitlistEntry();
        entry.setId(WAITLIST_ENTRY_ID);
        entry.setUserId(USER_ID);
        entry.setSessionId(SESSION_ID);
        entry.setStatus(WaitlistStatus.WAITING);

        var session = existingSession(0);
        existingActivity(ActivityStatus.PUBLISHED);
        if (hot) {
            session.setStartTime(BUSINESS_NOW.minusMinutes(1));
            session.setBookingEndTime(BUSINESS_NOW.minusHours(1));
        }
        when(sessions.isHotSession(SESSION_ID)).thenReturn(hot);
        when(waitlist.selectOwnedById(USER_ID, WAITLIST_ENTRY_ID)).thenReturn(entry);
        existingVenue();
        writeTransaction();
        when(actions.insert(any(AgentAction.class))).thenReturn(1);

        AgentActionResponse response = service.prepare(USER_ID, request);

        assertEquals(AgentActionType.CANCEL_WAITLIST, response.actionType());
        assertEquals(WAITLIST_ENTRY_ID, response.targetId());
        assertEquals(PENDING, response.status());
        assertEquals(hot ? "准备取消候补排队，确认后结果可能需要稍等片刻。"
                : "准备取消候补排队。", response.card().summary());
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionType.class, names = {"RESERVE", "JOIN_WAITLIST"})
    void prepareRejectsUnexpectedTargetId(AgentActionType type) {
        var request = new PrepareAgentActionRequest(REQUEST_ID, type, SESSION_ID, 77L);

        var error = assertThrows(BusinessException.class, () -> service.prepare(USER_ID, request));

        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
        assertEquals("目标记录ID与操作类型不匹配", error.getMessage());
        verifyNoInteractions(actions, sessions, transactions);
    }

    @Test
    void prepareRejectsUnknownSession() {
        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.NOT_FOUND);
        verify(sessions).selectById(SESSION_ID);
        verifyNoInteractions(activities, reservations, waitlist);
    }

    @Test
    void prepareRejectsMissingActivity() {
        existingSession(2);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
        verify(activities).selectById(ACTIVITY_ID);
        verifyNoInteractions(reservations, waitlist);
    }

    @ParameterizedTest
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "CANCELLED"})
    void prepareRejectsUnpublishedActivity(ActivityStatus status) {
        existingSession(2);
        existingActivity(status);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
        verifyNoInteractions(reservations, waitlist);
    }

    @ParameterizedTest
    @EnumSource(value = ActivitySessionStatus.class, names = {"CANCELLING", "CANCELLED"})
    void prepareRejectsNonScheduledSession(ActivitySessionStatus status) {
        existingSession(2).setStatus(status);
        existingActivity(ActivityStatus.PUBLISHED);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsSessionAtStartTime() {
        existingSession(2).setStartTime(BUSINESS_NOW);
        existingActivity(ActivityStatus.PUBLISHED);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsBookingBeforeItOpens() {
        existingSession(2).setBookingStartTime(BUSINESS_NOW.plusMinutes(1));
        existingActivity(ActivityStatus.PUBLISHED);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsBookingAtItsCutoff() {
        existingSession(2).setBookingEndTime(BUSINESS_NOW);
        existingActivity(ActivityStatus.PUBLISHED);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionType.class, names = {"RESERVE", "JOIN_WAITLIST"})
    void prepareHotReservationAndWaitlistLeaveCapacityAndQueueChecksToHotAdmission(AgentActionType type) {
        int remainingCapacity = type == RESERVE ? 0 : 2;
        existingSession(remainingCapacity);
        existingActivity(ActivityStatus.PUBLISHED);
        when(sessions.isHotSession(SESSION_ID)).thenReturn(true);
        existingVenue();
        writeTransaction();
        when(actions.insert(any())).thenReturn(1);

        var response = service.prepare(USER_ID, request(type));

        assertEquals(PENDING, response.status());
        assertEquals(remainingCapacity, response.card().remainingCapacitySnapshot());
        assertEquals(type == RESERVE ? "准备预约，该场次较热门、名额可能较少，确认后结果可能需要稍等片刻。"
                : "准备加入候补，该场次较热门，确认后结果可能需要稍等片刻。", response.card().summary());
        verifyNoInteractions(waitlist, hotReservationService);
    }

    @ParameterizedTest
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "CANCELLED", "PUBLISHED"})
    void prepareHotCancellationRequiresPublishedActivityAndOpenBooking(ActivityStatus status) {
        var session = existingSession(2);
        existingActivity(status);
        when(sessions.isHotSession(SESSION_ID)).thenReturn(true);
        existingReservation();
        if (status == ActivityStatus.PUBLISHED) {
            session.setBookingStartTime(BUSINESS_NOW.plusMinutes(1));
        }

        var request = new PrepareAgentActionRequest(REQUEST_ID, CANCEL_RESERVATION, SESSION_ID, RESERVATION_ID);
        assertPrepareFailure(request, ErrorCode.CONFLICT);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionType.class, names = {"RESERVE", "JOIN_WAITLIST"})
    void prepareRejectsAlreadyConfirmedReservation(AgentActionType type) {
        existingSession(2);
        existingActivity(ActivityStatus.PUBLISHED);
        when(reservations.countConfirmedByUserIdAndSessionId(USER_ID, SESSION_ID)).thenReturn(1L);

        assertPrepareFailure(request(type), ErrorCode.CONFLICT);
        verifyNoInteractions(waitlist);
    }

    @Test
    void prepareRejectsReserveWhenNoSeatRemains() {
        existingSession(0);
        existingActivity(ActivityStatus.PUBLISHED);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsReserveThatWouldBypassTheWaitlist() {
        existingSession(1);
        existingActivity(ActivityStatus.PUBLISHED);
        when(waitlist.countWaitingBySessionId(SESSION_ID)).thenReturn(1L);

        assertPrepareFailure(RESERVE_REQUEST, ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsUserAlreadyWaiting() {
        existingSession(0);
        existingActivity(ActivityStatus.PUBLISHED);
        when(waitlist.countWaitingByUserIdAndSessionId(USER_ID, SESSION_ID)).thenReturn(1L);

        assertPrepareFailure(request(JOIN_WAITLIST), ErrorCode.CONFLICT);
    }

    @Test
    void prepareRejectsJoinWaitlistWhenASeatIsAvailableAndQueueIsEmpty() {
        existingSession(1);
        existingActivity(ActivityStatus.PUBLISHED);

        var error = assertPrepareFailure(request(JOIN_WAITLIST), ErrorCode.CONFLICT);

        assertEquals("场次仍有名额，请直接预约", error.getMessage());
    }

    @Test
    void preparePersistsTheCardAndConfiguredExpiryWithoutTakingBusinessLocks() {
        var session = existingSession(1);
        session.setBookingStartTime(BUSINESS_NOW);
        existingActivity(ActivityStatus.PUBLISHED);
        existingVenue();
        writeTransaction();
        when(actions.insert(any())).thenReturn(1);

        var response = service.prepare(USER_ID, RESERVE_REQUEST);

        var row = ArgumentCaptor.forClass(AgentAction.class);
        var order = inOrder(actions, sessions, activities, venues, reservations, waitlist, transactions);
        order.verify(actions).selectByPrepareRequestId(USER_ID, REQUEST_ID);
        order.verify(sessions).selectById(SESSION_ID);
        order.verify(activities).selectById(ACTIVITY_ID);
        order.verify(sessions).isHotSession(SESSION_ID);
        order.verify(reservations).countConfirmedByUserIdAndSessionId(USER_ID, SESSION_ID);
        order.verify(waitlist).countWaitingBySessionId(SESSION_ID);
        order.verify(venues).selectById(VENUE_ID);
        var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        order.verify(transactions).getTransaction(definition.capture());
        order.verify(actions).insert(row.capture());
        order.verify(transactions).commit(transaction);
        verifyNoMoreInteractions(sessions, activities, venues, reservations, waitlist);

        assertAll(
                () -> assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED,
                        definition.getValue().getIsolationLevel()),
                () -> assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                        definition.getValue().getPropagationBehavior()),
                () -> assertEquals(USER_ID, row.getValue().getUserId()),
                () -> assertEquals(REQUEST_ID, row.getValue().getPrepareRequestId()),
                () -> assertEquals(utc(STORED_NOW.plusSeconds(TTL_SECONDS)), row.getValue().getExpiresAt()),
                () -> assertEquals(response.actionId(), row.getValue().getId()),
                () -> assertEquals(response.actionId(), UUID.fromString(response.actionId()).toString()),
                () -> assertEquals(PENDING, response.status()),
                () -> assertEquals(STORED_NOW, response.createdAt()),
                () -> assertEquals(STORED_NOW.plusSeconds(TTL_SECONDS), response.expiresAt()),
                () -> assertEquals(ACTIVITY_ID, response.card().activityId()),
                () -> assertEquals("城市音乐会", response.card().activityTitle()),
                () -> assertEquals("文化中心", response.card().venueName()),
                () -> assertEquals(session.getStartTime().atZone(CLOCK.getZone()).toInstant(), response.card().startsAt()),
                () -> assertEquals(session.getEndTime().atZone(CLOCK.getZone()).toInstant(), response.card().endsAt()),
                () -> assertEquals(1, response.card().remainingCapacitySnapshot()),
                () -> assertEquals("准备预约，当前名额较少，请及时确认。", response.card().summary()),
                () -> assertEquals(response.card(), json.readValue(row.getValue().getSummaryJson(), AgentActionCard.class)),
                () -> assertNull(response.confirmedAt()),
                () -> assertNull(response.result()),
                () -> assertNull(response.error())
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void prepareAllowsWaitlistWhenFullOrWhenQueueHasPriority(int remainingCapacity) {
        existingSession(remainingCapacity);
        existingActivity(ActivityStatus.PUBLISHED);
        existingVenue();
        if (remainingCapacity > 0) {
            when(waitlist.countWaitingBySessionId(SESSION_ID)).thenReturn(1L);
        }
        writeTransaction();
        when(actions.insert(any())).thenReturn(1);

        var response = service.prepare(USER_ID, request(JOIN_WAITLIST));

        assertEquals(JOIN_WAITLIST, response.actionType());
        assertEquals(remainingCapacity, response.card().remainingCapacitySnapshot());
        assertEquals("准备加入候补。", response.card().summary());
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 6})
    void prepareUsesConfiguredLowCapacityThresholdForReserveSummary(int remainingCapacity) {
        existingSession(remainingCapacity);
        existingActivity(ActivityStatus.PUBLISHED);
        existingVenue();
        writeTransaction();
        when(actions.insert(any())).thenReturn(1);

        var response = service.prepare(USER_ID, RESERVE_REQUEST);

        assertEquals(
                remainingCapacity <= LOW_CAPACITY_THRESHOLD ? "准备预约，当前名额较少，请及时确认。" : "准备预约。",
                response.card().summary()
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void prepareReplayUsesOriginalSnapshotWithoutPreflightOrWrite(boolean expired) {
        var row = storedAction(PENDING, expired ? STORED_NOW : STORED_NOW.plusSeconds(1));
        when(actions.selectByPrepareRequestId(USER_ID, REQUEST_ID)).thenReturn(row);

        var response = service.prepare(USER_ID, RESERVE_REQUEST);

        assertEquals(ACTION_ID, response.actionId());
        assertEquals(expired ? EXPIRED : PENDING, response.status());
        assertEquals(PENDING, row.getStatus());
        assertEquals("准备时的活动", response.card().activityTitle());
        verify(actions).selectByPrepareRequestId(USER_ID, REQUEST_ID);
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(sessions, activities, venues, reservations, waitlist, transactions);
    }

    @Test
    void prepareReplayRejectsChangedSessionOrActionType() {
        when(actions.selectByPrepareRequestId(USER_ID, REQUEST_ID))
                .thenReturn(storedAction(PENDING, STORED_NOW.plusSeconds(1)));

        var changedSession = new PrepareAgentActionRequest(REQUEST_ID, RESERVE, SESSION_ID + 1, null);
        assertEquals("重复的准备请求参数不一致", assertPrepareFailure(changedSession, ErrorCode.CONFLICT).getMessage());
        assertEquals("重复的准备请求参数不一致", assertPrepareFailure(request(JOIN_WAITLIST), ErrorCode.CONFLICT).getMessage());
        verifyNoInteractions(sessions, activities);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void prepareRereadsTheConcurrentWinnerAfterInsertRollback(boolean sameParameters) {
        var winner = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        if (!sameParameters) {
            winner.setSessionId(SESSION_ID + 1);
        }
        when(actions.selectByPrepareRequestId(USER_ID, REQUEST_ID)).thenReturn(null, winner);
        existingSession(2);
        existingActivity(ActivityStatus.PUBLISHED);
        existingVenue();
        writeTransaction();
        when(actions.insert(any())).thenThrow(new DuplicateKeyException("uk_agent_action_prepare"));

        if (sameParameters) {
            var response = service.prepare(USER_ID, RESERVE_REQUEST);
            assertEquals(winner.getId(), response.actionId());
            assertEquals("准备时的活动", response.card().activityTitle());
        } else {
            var error = assertThrows(BusinessException.class, () -> service.prepare(USER_ID, RESERVE_REQUEST));
            assertEquals(ErrorCode.CONFLICT, error.getErrorCode());
            assertEquals("重复的准备请求参数不一致", error.getMessage());
        }

        var order = inOrder(actions, transactions);
        order.verify(actions).selectByPrepareRequestId(USER_ID, REQUEST_ID);
        order.verify(transactions).getTransaction(any());
        order.verify(actions).insert(any());
        order.verify(transactions).rollback(transaction);
        order.verify(actions).selectByPrepareRequestId(USER_ID, REQUEST_ID);
        verify(transactions, never()).commit(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"bad-id", "1-1-1-1-1", "589a688806fe47a0b554c0761fd9d121"})
    void getRejectAndConfirmRefuseMalformedUuidBeforeAnyLookup(String id) {
        var getError = assertThrows(BusinessException.class, () -> service.get(USER_ID, id));
        var rejectError = assertThrows(BusinessException.class, () -> service.reject(USER_ID, id));
        var confirmError = assertThrows(BusinessException.class, () -> service.confirm(USER_ID, id, AUTH_VERSION));

        assertAll(
                () -> assertEquals(ErrorCode.BAD_REQUEST, getError.getErrorCode()),
                () -> assertEquals("操作ID格式不正确", getError.getMessage()),
                () -> assertEquals(ErrorCode.BAD_REQUEST, rejectError.getErrorCode()),
                () -> assertEquals("操作ID格式不正确", rejectError.getMessage()),
                () -> assertEquals(ErrorCode.BAD_REQUEST, confirmError.getErrorCode()),
                () -> assertEquals("操作ID格式不正确", confirmError.getMessage())
        );

        verifyNoInteractions(actions, transactions, accountWriteGuard, reservationService);
    }

    @Test
    void getComputesExpiryWithoutLockingOrUpdatingTheRow() {
        var row = storedAction(PENDING, STORED_NOW);
        when(actions.selectOwned(ACTION_ID, USER_ID)).thenReturn(row);

        var response = service.get(USER_ID, ACTION_ID.toUpperCase(Locale.ROOT));

        assertEquals(EXPIRED, response.status());
        assertEquals(PENDING, row.getStatus());
        verify(actions).selectOwned(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(transactions);
    }

    @Test
    void getTreatsAnUnownedOrMissingIdAsNotFound() {
        var error = assertThrows(BusinessException.class, () -> service.get(USER_ID, ACTION_ID));

        assertEquals(ErrorCode.NOT_FOUND, error.getErrorCode());
        assertEquals("操作记录不存在", error.getMessage());
        verify(actions).selectOwned(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
    }

    @Test
    void rejectLocksUpdatesAndCommitsPendingAction() {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(actions.updatePendingStatus(ACTION_ID, USER_ID, REJECTED, UPDATED_AT)).thenReturn(1);
        writeTransaction();

        var rejected = service.reject(USER_ID, ACTION_ID);

        assertEquals(REJECTED, rejected.status());
        assertNull(rejected.confirmedAt());
        verifyRejectTransaction(REJECTED);
    }

    @Test
    void rejectReturnsOriginalSnapshotWhenAlreadyRejected() {
        var row = storedAction(REJECTED, STORED_NOW.minusSeconds(1));
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();

        var rejected = service.reject(USER_ID, ACTION_ID);

        assertEquals(REJECTED, rejected.status());
        assertEquals(ACTION_ID, rejected.actionId());
        verify(actions).selectOwnedForUpdate(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verify(transactions).commit(transaction);
    }

    @Test
    void rejectCommitsExpiryBeforeReturningConflict() {
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(storedAction(PENDING, STORED_NOW));
        when(actions.updatePendingStatus(ACTION_ID, USER_ID, EXPIRED, UPDATED_AT)).thenReturn(1);
        writeTransaction();

        var error = assertThrows(BusinessException.class, () -> service.reject(USER_ID, ACTION_ID));

        assertEquals(ErrorCode.CONFLICT, error.getErrorCode());
        assertEquals("操作已过期", error.getMessage());
        verifyRejectTransaction(EXPIRED);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"PENDING", "REJECTED"}, mode = EnumSource.Mode.EXCLUDE)
    void rejectRefusesOtherStatesWithoutChangingThem(AgentActionStatus state) {
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(storedAction(state, STORED_NOW));
        writeTransaction();

        var error = assertThrows(BusinessException.class, () -> service.reject(USER_ID, ACTION_ID));

        assertEquals(ErrorCode.CONFLICT, error.getErrorCode());
        assertEquals("当前操作状态不允许拒绝", error.getMessage());
        verify(actions).selectOwnedForUpdate(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verify(transactions).commit(transaction);
    }

    @Test
    void rejectTreatsAnUnownedOrMissingIdAsNotFound() {
        writeTransaction();

        var error = assertThrows(BusinessException.class, () -> service.reject(USER_ID, ACTION_ID));

        assertEquals(ErrorCode.NOT_FOUND, error.getErrorCode());
        assertEquals("操作记录不存在", error.getMessage());
        verify(actions).selectOwnedForUpdate(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verify(transactions).commit(transaction);
    }

    @Test
    void confirmCommitsReservationAndSuccessSnapshotInTheSameTransaction() {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(reservationService.createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION))
                .thenReturn(new ReservationResponse(RESERVATION_ID, SESSION_ID,
                        ReservationStatus.CONFIRMED, BUSINESS_NOW, null));
        var result = new AgentActionResult(RESERVATION_ID, null);
        String resultJson = json.writeValueAsString(result);
        when(actions.markSucceeded(ACTION_ID, USER_ID, resultJson, UPDATED_AT, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID.toUpperCase(Locale.ROOT), AUTH_VERSION);

        var order = inOrder(actions, transactions, sessions, activities, reservationService);
        verifyConfirmLock(order);
        order.verify(sessions).isHotSession(SESSION_ID);
        order.verify(sessions).selectActivityIdBySessionId(SESSION_ID);
        order.verify(activities).selectByIdForShare(ACTIVITY_ID);
        order.verify(sessions).selectBySessionIdForUpdate(SESSION_ID);
        order.verify(sessions).isHotSession(SESSION_ID);
        order.verify(reservationService).createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION);
        order.verify(actions).markSucceeded(ACTION_ID, USER_ID, resultJson, UPDATED_AT, UPDATED_AT);
        order.verify(transactions).commit(transaction);
        verifyNoMoreInteractions(actions, transactions, reservationService);
        verifyNoInteractions(accountWriteGuard, waitlistService);
        assertAll(
                () -> assertEquals(ACTION_ID, response.actionId()),
                () -> assertEquals(SUCCEEDED, response.status()),
                () -> assertEquals(result, response.result()),
                () -> assertNull(response.error()),
                () -> assertEquals(STORED_NOW, response.confirmedAt()),
                () -> assertEquals(UPDATED_AT, row.getUpdatedAt())
        );
    }

    @Test
    void confirmCommitsWaitlistAndSuccessSnapshotInTheSameTransaction() {
        var row = pendingWaitlistAction();
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(waitlistService.apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION))
                .thenReturn(new WaitlistResponse(WAITLIST_ENTRY_ID, SESSION_ID,
                        WaitlistStatus.WAITING, BUSINESS_NOW, null, null));
        var result = new AgentActionResult(null, WAITLIST_ENTRY_ID);
        String resultJson = json.writeValueAsString(result);
        when(actions.markSucceeded(ACTION_ID, USER_ID, resultJson, UPDATED_AT, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        var order = inOrder(actions, transactions, waitlistService);
        verifyConfirmLock(order);
        order.verify(waitlistService).apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION);
        order.verify(actions).markSucceeded(ACTION_ID, USER_ID, resultJson, UPDATED_AT, UPDATED_AT);
        order.verify(transactions).commit(transaction);
        verifyNoMoreInteractions(actions, transactions, waitlistService);
        verifyNoInteractions(accountWriteGuard, reservationService);
        assertEquals(SUCCEEDED, response.status());
        assertEquals(result, response.result());
        assertNull(response.error());
        assertEquals(STORED_NOW, response.confirmedAt());
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"CONFLICT", "NOT_FOUND"})
    void confirmRecordsWaitlistFailureOnlyAfterTheExecutionTransactionRollsBack(ErrorCode code) {
        var row = pendingWaitlistAction();
        var failure = new BusinessException(code);
        lockNormalSession();
        when(transactions.getTransaction(any())).thenReturn(transaction, failureTransaction);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(waitlistService.apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION)).thenThrow(failure);
        when(actions.markFailed(ACTION_ID, USER_ID, code.name(), failure.getMessage(), UPDATED_AT, UPDATED_AT))
                .thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        var order = inOrder(transactions, actions, waitlistService, accountWriteGuard);
        verifyConfirmLock(order);
        order.verify(waitlistService).apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION);
        order.verify(transactions).rollback(transaction);
        verifyConfirmLock(order);
        order.verify(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);
        order.verify(actions).markFailed(ACTION_ID, USER_ID, code.name(), failure.getMessage(), UPDATED_AT, UPDATED_AT);
        order.verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, waitlistService, accountWriteGuard);
        verifyNoInteractions(reservationService);
        assertEquals(FAILED, response.status());
        assertEquals(new AgentActionError(code.name(), failure.getMessage()), response.error());
        assertNull(response.result());
    }

    @ParameterizedTest
    @MethodSource("unresolvedExecutionFailures")
    void confirmPropagatesOtherWaitlistFailuresWithoutOpeningTheFailureTransaction(RuntimeException failure) {
        var row = pendingWaitlistAction();
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(waitlistService.apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION)).thenThrow(failure);

        assertSame(failure, assertThrows(RuntimeException.class, () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        var order = inOrder(actions, transactions, waitlistService);
        verifyConfirmLock(order);
        order.verify(waitlistService).apply(USER_ID, WAITLIST_REQUEST, AUTH_VERSION);
        order.verify(transactions).rollback(transaction);
        verifyNoMoreInteractions(actions, transactions, waitlistService);
        verifyNoInteractions(accountWriteGuard, reservationService);
        assertEquals(PENDING, row.getStatus());
        assertNull(row.getConfirmedAt());
    }

    @ParameterizedTest
    @MethodSource("deterministicReservationFailures")
    void confirmRecordsDeterministicFailureOnlyAfterTheExecutionTransactionRollsBack(
            ErrorCode code, String message, String storedMessage) {
        var locked = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        reservationFailsThenRereads(locked, new BusinessException(code, message));
        when(actions.markFailed(ACTION_ID, USER_ID, code.name(), storedMessage, UPDATED_AT, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        var order = verifyPhaseBGuard();
        order.verify(actions).markFailed(ACTION_ID, USER_ID, code.name(), storedMessage, UPDATED_AT, UPDATED_AT);
        order.verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
        assertAll(
                () -> assertEquals(FAILED, response.status()),
                () -> assertEquals(new AgentActionError(code.name(), storedMessage), response.error()),
                () -> assertNull(response.result()),
                () -> assertEquals(STORED_NOW, response.confirmedAt()),
                () -> assertEquals(UPDATED_AT, locked.getUpdatedAt())
        );
    }

    private static Stream<Arguments> deterministicReservationFailures() {
        String maxMessage = "名".repeat(255);
        return Stream.of(
                Arguments.of(ErrorCode.CONFLICT, "场次名额不足", "场次名额不足"),
                Arguments.of(ErrorCode.NOT_FOUND, "场次已删除", "场次已删除"),
                Arguments.of(ErrorCode.CONFLICT, maxMessage + "额", maxMessage),
                Arguments.of(ErrorCode.CONFLICT, null, ErrorCode.CONFLICT.getDefaultMessage()),
                Arguments.of(ErrorCode.NOT_FOUND, "  ", ErrorCode.NOT_FOUND.getDefaultMessage())
        );
    }

    @ParameterizedTest
    @MethodSource("unresolvedExecutionFailures")
    void confirmPropagatesOtherFailuresWithoutOpeningTheFailureTransaction(RuntimeException failure) {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(reservationService.createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION)).thenThrow(failure);

        assertSame(failure, assertThrows(RuntimeException.class, () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        var order = inOrder(actions, transactions, reservationService);
        verifyConfirmLock(order);
        order.verify(reservationService).createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION);
        order.verify(transactions).rollback(transaction);
        verify(transactions).getTransaction(any());
        verifyNoMoreInteractions(actions, transactions, reservationService);
        verifyNoInteractions(accountWriteGuard);
        assertEquals(PENDING, row.getStatus());
        assertNull(row.getConfirmedAt());
    }

    private static Stream<RuntimeException> unresolvedExecutionFailures() {
        return Stream.of(
                new BusinessException(ErrorCode.UNAUTHORIZED),
                new BusinessException(ErrorCode.SERVICE_UNAVAILABLE),
                new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR),
                new BusinessException(ErrorCode.BAD_REQUEST),
                new BusinessException(ErrorCode.FORBIDDEN),
                new DataAccessResourceFailureException("connection unavailable"),
                new CannotAcquireLockException("cannot acquire session lock")
        );
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"SUCCEEDED", "FAILED"})
    void confirmPhaseBReturnsTheFirstCommittedExecutionSnapshot(AgentActionStatus status) {
        var winner = executedAction(status);
        reservationFailsThenRereads(winner, new BusinessException(ErrorCode.CONFLICT, "本次预约未成功"));

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertExecutedSnapshot(status, response);
        verifyPhaseBGuard().verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"REJECTED", "EXPIRED"})
    void confirmPhaseBRefusesOtherStatesWithoutOverwritingThem(AgentActionStatus status) {
        var winner = storedAction(status, STORED_NOW.plusSeconds(1));
        reservationFailsThenRereads(winner, new BusinessException(ErrorCode.CONFLICT));

        assertConfirmFailure(ErrorCode.CONFLICT, "当前操作状态不允许确认");

        assertEquals(status, winner.getStatus());
        verifyPhaseBGuard().verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"EXECUTING", "UNKNOWN"})
    void confirmPhaseBReturnsConcurrentHotSnapshotWithoutSubmittingOrOverwriting(AgentActionStatus status) {
        var winner = hotAction(status, RESERVE, null);
        reservationFailsThenRereads(winner, new BusinessException(ErrorCode.CONFLICT));

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(status, response.status());
        assertEquals(HOT_CONFIRMED_AT, response.confirmedAt());
        verifyPhaseBGuard().verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
        verifyNoInteractions(hotReservationService);
    }

    @Test
    void confirmPhaseBChecksTheAccountBeforeReturningNotFound() {
        reservationFailsThenRereads(null, new BusinessException(ErrorCode.NOT_FOUND));

        assertConfirmFailure(ErrorCode.NOT_FOUND, "操作记录不存在");

        verifyPhaseBGuard().verify(transactions).commit(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
    }

    @Test
    void confirmPhaseBWithAStaleAuthVersionRollsBackWithoutWritingFailed() {
        var locked = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        reservationFailsThenRereads(locked, new BusinessException(ErrorCode.CONFLICT));
        var unauthorized = new BusinessException(ErrorCode.UNAUTHORIZED);
        doThrow(unauthorized).when(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);

        assertSame(unauthorized, assertThrows(BusinessException.class,
                () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        assertEquals(PENDING, locked.getStatus());
        assertNull(locked.getConfirmedAt());
        verifyPhaseBGuard().verify(transactions).rollback(failureTransaction);
        verifyNoMoreInteractions(actions, transactions, reservationService, accountWriteGuard);
    }

    @Test
    void confirmPhaseAChecksTheAccountBeforeReturningNotFound() {
        writeTransaction();

        assertConfirmFailure(ErrorCode.NOT_FOUND, "操作记录不存在");

        verifyGuardedPhaseACommit();
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"SUCCEEDED", "FAILED"})
    void confirmPhaseAChecksTheAccountBeforeReturningAnExecutionSnapshot(AgentActionStatus status) {
        var row = executedAction(status);
        writeTransaction();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertExecutedSnapshot(status, response);
        verifyGuardedPhaseACommit();
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"REJECTED", "EXPIRED", "EXECUTING", "UNKNOWN"})
    void confirmPhaseAChecksTheAccountBeforeRefusingOtherStates(AgentActionStatus status) {
        var row = storedAction(status, STORED_NOW);
        writeTransaction();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);

        assertConfirmFailure(ErrorCode.CONFLICT, "当前操作状态不允许确认");

        assertEquals(status, row.getStatus());
        verifyGuardedPhaseACommit();
    }

    @Test
    void confirmChecksTheAccountAndCommitsExpiryBeforeReturningConflict() {
        var row = storedAction(PENDING, STORED_NOW);
        writeTransaction();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(actions.updatePendingStatus(ACTION_ID, USER_ID, EXPIRED, UPDATED_AT)).thenReturn(1);

        assertConfirmFailure(ErrorCode.CONFLICT, "操作已过期");

        var order = verifyPhaseAGuard();
        order.verify(actions).updatePendingStatus(ACTION_ID, USER_ID, EXPIRED, UPDATED_AT);
        order.verify(transactions).commit(transaction);
        verifyNoMoreInteractions(actions, transactions, accountWriteGuard);
        verifyNoInteractions(reservationService);
        assertNull(row.getConfirmedAt());
    }

    @Test
    void confirmWithAStaleAuthVersionCannotExpireAPendingAction() {
        var row = storedAction(PENDING, STORED_NOW);
        writeTransaction();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        var unauthorized = new BusinessException(ErrorCode.UNAUTHORIZED);
        doThrow(unauthorized).when(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);

        assertSame(unauthorized, assertThrows(BusinessException.class,
                () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        verifyPhaseAGuard().verify(transactions).rollback(transaction);
        verifyNoMoreInteractions(actions, transactions, accountWriteGuard);
        verifyNoInteractions(reservationService);
        assertEquals(PENDING, row.getStatus());
        assertNull(row.getConfirmedAt());
    }

    @Test
    void confirmExecutesCancelReservationAndMarksSucceeded() {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        row.setActionType(AgentActionType.CANCEL_RESERVATION);
        row.setTargetId(RESERVATION_ID);
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(reservationService.cancelReservation(USER_ID, RESERVATION_ID, AUTH_VERSION))
                .thenReturn(new ReservationResponse(RESERVATION_ID, SESSION_ID, ReservationStatus.CANCELLED, BUSINESS_NOW, BUSINESS_NOW));
        when(actions.markSucceeded(ACTION_ID, USER_ID,
                json.writeValueAsString(new AgentActionResult(RESERVATION_ID, null)), UPDATED_AT, UPDATED_AT)).thenReturn(1);

        AgentActionResponse response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(SUCCEEDED, response.status());
        assertEquals(RESERVATION_ID, response.result().reservationOrderId());
        assertNull(response.result().waitlistEntryId());
        verify(reservationService).cancelReservation(USER_ID, RESERVATION_ID, AUTH_VERSION);
    }

    @Test
    void confirmExecutesCancelWaitlistAndMarksSucceeded() {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        row.setActionType(AgentActionType.CANCEL_WAITLIST);
        row.setTargetId(WAITLIST_ENTRY_ID);
        writeTransaction();
        lockNormalSession();
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(waitlistService.cancel(USER_ID, WAITLIST_ENTRY_ID, AUTH_VERSION))
                .thenReturn(new WaitlistResponse(WAITLIST_ENTRY_ID, SESSION_ID, WaitlistStatus.CANCELLED, BUSINESS_NOW, null, BUSINESS_NOW));
        when(actions.markSucceeded(ACTION_ID, USER_ID,
                json.writeValueAsString(new AgentActionResult(null, WAITLIST_ENTRY_ID)), UPDATED_AT, UPDATED_AT)).thenReturn(1);

        AgentActionResponse response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(SUCCEEDED, response.status());
        assertNull(response.result().reservationOrderId());
        assertEquals(WAITLIST_ENTRY_ID, response.result().waitlistEntryId());
        verify(waitlistService).cancel(USER_ID, WAITLIST_ENTRY_ID, AUTH_VERSION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmCommitsPrivateHotRequestBeforeSubmitting(boolean switchedUnderLock) {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(transactions.getTransaction(any())).thenReturn(transaction, failureTransaction);
        if (switchedUnderLock) {
            lockNormalSession();
            when(sessions.isHotSession(SESSION_ID)).thenReturn(false, true);
        } else {
            when(sessions.isHotSession(SESSION_ID)).thenReturn(true);
        }
        when(actions.markExecutingHot(eq(ACTION_ID), eq(USER_ID), anyString(), eq(UPDATED_AT))).thenReturn(1);
        when(hotReservationService.submit(eq(SESSION_ID), eq(USER_ID), eq(7L), any()))
                .thenAnswer(call -> new HotCommandResponse(
                        call.getArgument(3, HotCommandRequest.class).requestId(), "ACCEPTED", null, null));
        when(actions.settleHotStatus(eq(ACTION_ID), eq(USER_ID), anyString(), eq(EXECUTING),
                eq(null), eq(null), eq(null), eq(UPDATED_AT))).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        var order = inOrder(transactions, actions, sessions, activities, accountWriteGuard, hotReservationService);
        verifyConfirmLock(order);
        order.verify(sessions).isHotSession(SESSION_ID);
        if (switchedUnderLock) {
            order.verify(sessions).selectActivityIdBySessionId(SESSION_ID);
            order.verify(activities).selectByIdForShare(ACTIVITY_ID);
            order.verify(sessions).selectBySessionIdForUpdate(SESSION_ID);
            order.verify(sessions).isHotSession(SESSION_ID);
        }
        order.verify(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);
        var requestId = ArgumentCaptor.forClass(String.class);
        order.verify(actions).markExecutingHot(eq(ACTION_ID), eq(USER_ID), requestId.capture(), eq(UPDATED_AT));
        order.verify(transactions).commit(transaction);
        order.verify(hotReservationService).submit(SESSION_ID, USER_ID, 7L,
                new HotCommandRequest(requestId.getValue(), HotCommand.Kind.RESERVE, null));
        order.verify(transactions).getTransaction(any());
        order.verify(actions).settleHotStatus(ACTION_ID, USER_ID, requestId.getValue(), EXECUTING,
                null, null, null, UPDATED_AT);
        order.verify(transactions).commit(failureTransaction);

        assertEquals(requestId.getValue(), UUID.fromString(requestId.getValue()).toString());
        assertNotEquals(ACTION_ID, requestId.getValue());
        assertEquals(EXECUTING, response.status());
        assertEquals(STORED_NOW, response.confirmedAt());
        assertNull(response.result());
        assertNull(response.error());
        verifyNoInteractions(reservationService, waitlistService);
    }

    @ParameterizedTest
    @MethodSource("hotCommandKinds")
    void confirmReusesSavedRequestAfterExpiryAndMapsTheSuccessfulResult(
            AgentActionStatus status, AgentActionType type, HotCommand.Kind kind, Long targetId,
            long businessId, AgentActionResult result) {
        var row = hotAction(status, type, targetId);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(transactions.getTransaction(any())).thenReturn(transaction, failureTransaction);
        var request = new HotCommandRequest(HOT_REQUEST_ID, kind, targetId);
        when(hotReservationService.submit(SESSION_ID, USER_ID, 7L, request))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, "SUCCEEDED", businessId, null));
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, SUCCEEDED,
                json.writeValueAsString(result), null, null, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        var order = inOrder(transactions, actions, accountWriteGuard, hotReservationService);
        verifyConfirmLock(order);
        order.verify(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);
        order.verify(transactions).commit(transaction);
        order.verify(hotReservationService).submit(SESSION_ID, USER_ID, 7L, request);
        order.verify(transactions).commit(failureTransaction);
        assertEquals(SUCCEEDED, response.status());
        assertEquals(HOT_CONFIRMED_AT, response.confirmedAt());
        assertEquals(result, response.result());
        assertNull(response.error());
        verifyNoInteractions(sessions, activities, reservationService, waitlistService);
    }

    private static Stream<Arguments> hotCommandKinds() {
        return Stream.of(
                Arguments.of(EXECUTING, RESERVE, HotCommand.Kind.RESERVE, null,
                        RESERVATION_ID, new AgentActionResult(RESERVATION_ID, null)),
                Arguments.of(UNKNOWN, CANCEL_RESERVATION, HotCommand.Kind.CANCEL_RESERVATION, RESERVATION_ID,
                        RESERVATION_ID, new AgentActionResult(RESERVATION_ID, null)),
                Arguments.of(UNKNOWN, JOIN_WAITLIST, HotCommand.Kind.JOIN_WAITLIST, null,
                        WAITLIST_ENTRY_ID, new AgentActionResult(null, WAITLIST_ENTRY_ID)),
                Arguments.of(EXECUTING, CANCEL_WAITLIST, HotCommand.Kind.LEAVE_WAITLIST, WAITLIST_ENTRY_ID,
                        WAITLIST_ENTRY_ID, new AgentActionResult(null, WAITLIST_ENTRY_ID))
        );
    }

    @Test
    void confirmWithStaleAuthCannotReplayHotRequest() {
        var row = hotAction(UNKNOWN, RESERVE, null);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();
        var unauthorized = new BusinessException(ErrorCode.UNAUTHORIZED);
        doThrow(unauthorized).when(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);

        assertSame(unauthorized, assertThrows(BusinessException.class,
                () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        verifyPhaseAGuard().verify(transactions).rollback(transaction);
        verifyNoMoreInteractions(actions, transactions);
        verifyNoInteractions(hotReservationService);
    }

    @ParameterizedTest
    @MethodSource("unknownHotSubmitFailures")
    void confirmKeepsRequestIdWhenHotSubmitFailsWithoutDefinitiveOutcome(RuntimeException failure) {
        var row = hotAction(EXECUTING, RESERVE, null);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();
        when(hotReservationService.submit(SESSION_ID, USER_ID, 7L,
                new HotCommandRequest(HOT_REQUEST_ID, HotCommand.Kind.RESERVE, null))).thenThrow(failure);
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, UNKNOWN,
                null, null, null, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(UNKNOWN, response.status());
        assertEquals(HOT_REQUEST_ID, row.getHotRequestId());
        assertEquals(HOT_CONFIRMED_AT, response.confirmedAt());
        assertNull(response.result());
        assertNull(response.error());
    }

    private static Stream<RuntimeException> unknownHotSubmitFailures() {
        return Stream.of(
                new HotAdmissionRejectedException(ErrorCode.CONFLICT, "FULL"),
                new HotAdmissionRejectedException(ErrorCode.SERVICE_UNAVAILABLE, "UNAVAILABLE"),
                new BusinessException(ErrorCode.SERVICE_UNAVAILABLE),
                new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR),
                new DataAccessResourceFailureException("connection unavailable"),
                new IllegalStateException("publish timed out")
        );
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"BAD_REQUEST", "CONFLICT", "NOT_FOUND"})
    void confirmSettlesDeterministicHotSubmitFailure(ErrorCode code) {
        var row = hotAction(EXECUTING, RESERVE, null);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();
        String truncated = "错".repeat(255);
        when(hotReservationService.submit(SESSION_ID, USER_ID, 7L,
                new HotCommandRequest(HOT_REQUEST_ID, HotCommand.Kind.RESERVE, null)))
                .thenThrow(new BusinessException(code, truncated + "误"));
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, FAILED,
                null, code.name(), truncated, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(FAILED, response.status());
        assertNull(response.result());
        assertEquals(new AgentActionError(code.name(), truncated), response.error());
    }

    @Test
    void confirmSettlesUnknownPublisherOutcomeWithoutClearingRequestId() {
        var row = hotAction(EXECUTING, RESERVE, null);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();
        when(hotReservationService.submit(SESSION_ID, USER_ID, 7L,
                new HotCommandRequest(HOT_REQUEST_ID, HotCommand.Kind.RESERVE, null)))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, "UNKNOWN", null, null));
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, UNKNOWN,
                null, null, null, UPDATED_AT)).thenReturn(1);

        var response = service.confirm(USER_ID, ACTION_ID, AUTH_VERSION);

        assertEquals(UNKNOWN, response.status());
        assertEquals(HOT_REQUEST_ID, row.getHotRequestId());
        assertNull(response.result());
        assertNull(response.error());
    }

    @Test
    void confirmReportsSettlementFailureAfterCommittingTheRecoveryPoint() {
        var row = hotAction(EXECUTING, RESERVE, null);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID)).thenReturn(row);
        when(transactions.getTransaction(any())).thenReturn(transaction, failureTransaction);
        var request = new HotCommandRequest(HOT_REQUEST_ID, HotCommand.Kind.RESERVE, null);
        when(hotReservationService.submit(SESSION_ID, USER_ID, 7L, request))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, "ACCEPTED", null, null));
        var failure = new DataAccessResourceFailureException("connection unavailable");
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, EXECUTING,
                null, null, null, UPDATED_AT)).thenThrow(failure);

        assertSame(failure, assertThrows(RuntimeException.class,
                () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION)));

        var order = inOrder(transactions, hotReservationService);
        order.verify(transactions).commit(transaction);
        order.verify(hotReservationService).submit(SESSION_ID, USER_ID, 7L, request);
        order.verify(transactions).rollback(failureTransaction);
        assertEquals(EXECUTING, row.getStatus());
        assertEquals(HOT_REQUEST_ID, row.getHotRequestId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "ACCEPTED", "RECOVERING"})
    void getProjectsOpenHotStatusWithoutWriting(String status) {
        AgentActionStatus persisted = status.equals("ACCEPTED") ? UNKNOWN : EXECUTING;
        var row = hotAction(persisted, RESERVE, null);
        when(actions.selectOwned(ACTION_ID, USER_ID)).thenReturn(row);
        when(hotReservationService.query(SESSION_ID, USER_ID, HOT_REQUEST_ID))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, status, null, null));

        var response = service.get(USER_ID, ACTION_ID);

        assertEquals(status.equals("UNKNOWN") ? UNKNOWN : EXECUTING, response.status());
        assertEquals(HOT_CONFIRMED_AT, response.confirmedAt());
        verify(actions).selectOwned(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(transactions);
    }

    @Test
    void getReturnsOpenSnapshotWhenHotQueryFails() {
        var row = hotAction(EXECUTING, RESERVE, null);
        when(actions.selectOwned(ACTION_ID, USER_ID)).thenReturn(row);
        when(hotReservationService.query(SESSION_ID, USER_ID, HOT_REQUEST_ID))
                .thenThrow(new DataAccessResourceFailureException("connection unavailable"));

        var response = service.get(USER_ID, ACTION_ID);

        assertEquals(EXECUTING, response.status());
        verify(actions).selectOwned(ACTION_ID, USER_ID);
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(transactions);
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"SUCCEEDED", "FAILED"})
    void getSettlesTerminalHotResultAfterQueryReturns(AgentActionStatus status) {
        var row = hotAction(EXECUTING, CANCEL_WAITLIST, WAITLIST_ENTRY_ID);
        when(actions.selectOwned(ACTION_ID, USER_ID)).thenReturn(row);
        writeTransaction();
        var result = status == SUCCEEDED ? new AgentActionResult(null, WAITLIST_ENTRY_ID) : null;
        String reason = "候".repeat(255);
        var error = status == FAILED ? new AgentActionError(ErrorCode.CONFLICT.name(), reason) : null;
        when(hotReservationService.query(SESSION_ID, USER_ID, HOT_REQUEST_ID))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, status.name(),
                        result == null ? null : WAITLIST_ENTRY_ID, error == null ? null : reason + "补"));
        String resultJson = result == null ? null : json.writeValueAsString(result);
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, status, resultJson,
                error == null ? null : error.code(), error == null ? null : error.message(), UPDATED_AT))
                .thenReturn(1);

        var response = service.get(USER_ID, ACTION_ID);

        var order = inOrder(actions, hotReservationService, transactions);
        order.verify(actions).selectOwned(ACTION_ID, USER_ID);
        order.verify(hotReservationService).query(SESSION_ID, USER_ID, HOT_REQUEST_ID);
        order.verify(transactions).getTransaction(any());
        order.verify(actions).settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, status, resultJson,
                error == null ? null : error.code(), error == null ? null : error.message(), UPDATED_AT);
        order.verify(transactions).commit(transaction);
        assertEquals(status, response.status());
        assertEquals(result, response.result());
        assertEquals(error, response.error());
    }

    @Test
    void getReturnsCommittedWinnerWhenHotSettlementLostTheRace() {
        var row = hotAction(UNKNOWN, RESERVE, null);
        var winner = executedAction(SUCCEEDED);
        winner.setHotRequestId(HOT_REQUEST_ID);
        when(actions.selectOwned(ACTION_ID, USER_ID)).thenReturn(row, winner);
        writeTransaction();
        String reason = "场次名额不足";
        when(hotReservationService.query(SESSION_ID, USER_ID, HOT_REQUEST_ID))
                .thenReturn(new HotCommandResponse(HOT_REQUEST_ID, "FAILED", null, reason));
        when(actions.settleHotStatus(ACTION_ID, USER_ID, HOT_REQUEST_ID, FAILED,
                null, ErrorCode.CONFLICT.name(), reason, UPDATED_AT)).thenReturn(0);

        var response = service.get(USER_ID, ACTION_ID);

        assertExecutedSnapshot(SUCCEEDED, response);
    }

    private AgentAction hotAction(AgentActionStatus status, AgentActionType type, Long targetId) {
        var row = storedAction(status, STORED_NOW.minusSeconds(1));
        row.setActionType(type);
        row.setTargetId(targetId);
        row.setConfirmedAt(utc(HOT_CONFIRMED_AT));
        row.setHotRequestId(HOT_REQUEST_ID);
        return row;
    }

    private AgentAction pendingWaitlistAction() {
        var row = storedAction(PENDING, STORED_NOW.plusSeconds(1));
        row.setActionType(JOIN_WAITLIST);
        return row;
    }

    private void assertConfirmFailure(ErrorCode code, String message) {
        var exception = assertThrows(BusinessException.class, () -> service.confirm(USER_ID, ACTION_ID, AUTH_VERSION));
        assertEquals(code, exception.getErrorCode());
        assertEquals(message, exception.getMessage());
    }

    private AgentAction executedAction(AgentActionStatus state) {
        var row = storedAction(state, STORED_NOW.minusSeconds(5));
        row.setConfirmedAt(utc(STORED_NOW.minusSeconds(10)));
        row.setUpdatedAt(row.getConfirmedAt());
        if (state == SUCCEEDED) {
            row.setResultJson(json.writeValueAsString(new AgentActionResult(RESERVATION_ID, null)));
        } else {
            row.setErrorCode(ErrorCode.NOT_FOUND.name());
            row.setErrorMessage("首次确认时场次不存在");
        }
        return row;
    }

    private void assertExecutedSnapshot(AgentActionStatus status, AgentActionResponse response) {
        assertEquals(status, response.status());
        assertEquals(STORED_NOW.minusSeconds(10), response.confirmedAt());
        assertEquals(status == SUCCEEDED ? new AgentActionResult(RESERVATION_ID, null) : null, response.result());
        assertEquals(status == FAILED ? new AgentActionError(ErrorCode.NOT_FOUND.name(), "首次确认时场次不存在") : null,
                response.error());
    }

    private void reservationFailsThenRereads(AgentAction locked, BusinessException failure) {
        lockNormalSession();
        when(transactions.getTransaction(any())).thenReturn(transaction, failureTransaction);
        when(actions.selectOwnedForUpdate(ACTION_ID, USER_ID))
                .thenReturn(storedAction(PENDING, STORED_NOW.plusSeconds(1)), locked);
        when(reservationService.createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION)).thenThrow(failure);
    }

    private void lockNormalSession() {
        var activity = new Activity();
        activity.setId(ACTIVITY_ID);
        var session = new ActivitySession();
        session.setId(SESSION_ID);
        session.setActivityId(ACTIVITY_ID);
        when(sessions.selectActivityIdBySessionId(SESSION_ID)).thenReturn(ACTIVITY_ID);
        when(activities.selectByIdForShare(ACTIVITY_ID)).thenReturn(activity);
        when(sessions.selectBySessionIdForUpdate(SESSION_ID)).thenReturn(session);
    }

    private InOrder verifyPhaseBGuard() {
        var order = inOrder(transactions, actions, reservationService, accountWriteGuard);
        verifyConfirmLock(order);
        order.verify(reservationService).createReservation(USER_ID, RESERVATION_REQUEST, AUTH_VERSION);
        order.verify(transactions).rollback(transaction);
        verifyConfirmLock(order);
        order.verify(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);
        return order;
    }

    private void verifyGuardedPhaseACommit() {
        verifyPhaseAGuard().verify(transactions).commit(transaction);
        verifyNoMoreInteractions(actions, transactions, accountWriteGuard);
        verifyNoInteractions(reservationService, waitlistService);
    }

    private InOrder verifyPhaseAGuard() {
        var order = inOrder(transactions, actions, accountWriteGuard);
        verifyConfirmLock(order);
        order.verify(accountWriteGuard).requireCurrent(USER_ID, AUTH_VERSION);
        return order;
    }

    private void verifyConfirmLock(InOrder order) {
        var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        order.verify(transactions).getTransaction(definition.capture());
        order.verify(actions).selectOwnedForUpdate(ACTION_ID, USER_ID);
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, definition.getValue().getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, definition.getValue().getPropagationBehavior());
    }

    private void verifyRejectTransaction(AgentActionStatus expectedStatus) {
        var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        var order = inOrder(actions, transactions);
        order.verify(transactions).getTransaction(definition.capture());
        order.verify(actions).selectOwnedForUpdate(ACTION_ID, USER_ID);
        order.verify(actions).updatePendingStatus(ACTION_ID, USER_ID, expectedStatus, UPDATED_AT);
        order.verify(transactions).commit(transaction);
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, definition.getValue().getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, definition.getValue().getPropagationBehavior());
        verify(transactions, never()).rollback(any());
    }

    private BusinessException assertPrepareFailure(PrepareAgentActionRequest request, ErrorCode errorCode) {
        var error = assertThrows(BusinessException.class, () -> service.prepare(USER_ID, request));
        assertEquals(errorCode, error.getErrorCode());
        verify(actions, never()).insert(any());
        verifyNoInteractions(transactions);
        return error;
    }

    private static PrepareAgentActionRequest request(AgentActionType type) {
        return new PrepareAgentActionRequest(REQUEST_ID, type, SESSION_ID, null);
    }

    private ActivitySession existingSession(int remainingCapacity) {
        var session = new ActivitySession();
        session.setId(SESSION_ID);
        session.setActivityId(ACTIVITY_ID);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setStartTime(BUSINESS_NOW.plusHours(2));
        session.setEndTime(BUSINESS_NOW.plusHours(3));
        session.setBookingStartTime(BUSINESS_NOW.minusDays(1));
        session.setBookingEndTime(BUSINESS_NOW.plusHours(1));
        session.setRemainingCapacity(remainingCapacity);
        when(sessions.selectById(SESSION_ID)).thenReturn(session);
        return session;
    }

    private void existingActivity(ActivityStatus status) {
        var activity = new Activity();
        activity.setId(ACTIVITY_ID);
        activity.setVenueId(VENUE_ID);
        activity.setTitle("城市音乐会");
        activity.setStatus(status);
        when(activities.selectById(ACTIVITY_ID)).thenReturn(activity);
    }

    private void existingVenue() {
        var venue = new Venue();
        venue.setId(VENUE_ID);
        venue.setName("文化中心");
        when(venues.selectById(VENUE_ID)).thenReturn(venue);
    }

    private void existingReservation() {
        var order = new ReservationOrder();
        order.setId(RESERVATION_ID);
        order.setUserId(USER_ID);
        order.setSessionId(SESSION_ID);
        order.setStatus(ReservationStatus.CONFIRMED);
        when(reservations.selectById(RESERVATION_ID)).thenReturn(order);
    }

    private void writeTransaction() {
        when(transactions.getTransaction(any())).thenReturn(transaction);
    }

    private AgentAction storedAction(AgentActionStatus state, Instant expiresAt) {
        var row = new AgentAction();
        row.setId(ACTION_ID);
        row.setUserId(USER_ID);
        row.setPrepareRequestId(REQUEST_ID);
        row.setActionType(RESERVE);
        row.setSessionId(SESSION_ID);
        row.setStatus(state);
        row.setExpiresAt(utc(expiresAt));
        row.setCreatedAt(utc(STORED_NOW.minusSeconds(TTL_SECONDS)));
        row.setUpdatedAt(row.getCreatedAt());
        row.setSummaryJson(json.writeValueAsString(new AgentActionCard(ACTIVITY_ID, "准备时的活动", "文化中心",
                NOW.plusSeconds(3600), NOW.plusSeconds(7200), 1, "确认前不锁定名额")));
        return row;
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }
}
