package com.localhub.outbox.service;

import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.notification.service.NotificationService;
import com.localhub.outbox.domain.*;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ReservationConfirmedPayload;
import com.localhub.outbox.payload.WaitlistSuccessPayload;
import com.localhub.outbox.service.impl.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证事件写入、处理和退避规则，真实事务与行锁另由MySQL测试验证 */
class OutboxServicesTest {
    private static final Instant NOW = Instant.parse("2026-10-31T02:00:00.123Z");
    private static final LocalDateTime UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneId.of("Asia/Shanghai"));
    private static final String ID = "c13a4bb0-95fa-4086-85b9-548573559102";
    private static final String ATTEMPT_ID = "85dc6a8e-0d1c-407c-ac75-979edb5a5965";
    private static final OutboxProcessingClaim CLAIM = new OutboxProcessingClaim(ID, ATTEMPT_ID);
    private final JsonMapper json = JsonMapper.builder().build();
    private final OutboxEventMapper mapper = mock(OutboxEventMapper.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final OutboxEventServiceImpl writer = new OutboxEventServiceImpl(mapper, json, CLOCK);
    private final OutboxEventProcessingServiceImpl processor =
            new OutboxEventProcessingServiceImpl(mapper, notifications, json, CLOCK,
                    mock(ActivityChangeMapper.class));
    private final OutboxEventFailureServiceImpl failures = new OutboxEventFailureServiceImpl(mapper, CLOCK);

    @Test
    void writer_shouldPersistCompletePendingEventWithUtcAndEscapedPayload() {
        when(mapper.insert(any(OutboxEvent.class))).thenReturn(1);
        writer.recordWaitlistSuccess(7L, 300L, 9001L, "摄影\"体验\"活动");
        var captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(mapper).insert(captor.capture());
        var event = captor.getValue();
        var payload = json.readValue(event.getPayload(), WaitlistSuccessPayload.class);
        assertAll(
                () -> assertEquals(UUID.fromString(event.getId()).toString(), event.getId()),
                () -> assertEquals(OutboxEventType.WAITLIST_SUCCESS, event.getEventType()),
                () -> assertEquals("WAITLIST_SUCCESS:300", event.getDedupKey()),
                () -> assertEquals(OutboxEventStatus.PENDING, event.getStatus()),
                () -> assertEquals(0, event.getRetryCount()),
                () -> assertEquals(UTC, event.getNextRetryAt()),
                () -> assertEquals(UTC, event.getCreatedAt()),
                () -> assertEquals(UTC, event.getUpdatedAt()),
                () -> assertNull(event.getProcessedAt()),
                () -> assertNull(event.getLastError()),
                () -> assertEquals(new WaitlistSuccessPayload(7L, 300L, 9001L, "摄影\"体验\"活动"), payload));
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "waitlist", "order", "title-null", "title-blank"})
    void writer_shouldRejectInvalidInputWithoutWriting(String bad) {
        assertThrows(BusinessException.class, () -> writer.recordWaitlistSuccess(
                bad.equals("user") ? null : 7L, bad.equals("waitlist") ? 0L : 300L,
                bad.equals("order") ? -1L : 9001L,
                bad.equals("title-null") ? null : bad.equals("title-blank") ? " " : "摄影活动"));
        verifyNoInteractions(mapper);
    }

    @Test
    void reservationWriterTruncatesToUtcMilliseconds() {
        var subMillisecondClock = Clock.fixed(NOW.plusNanos(700_000), CLOCK.getZone());
        var reservationWriter = new OutboxEventServiceImpl(mapper, json, subMillisecondClock);
        when(mapper.insert(any(OutboxEvent.class))).thenReturn(1);

        reservationWriter.recordReservationConfirmed(7L, 9001L, "活动");

        var captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(mapper).insert(captor.capture());
        var event = captor.getValue();
        assertEquals(UTC, event.getCreatedAt());
        assertEquals(UTC, event.getNextRetryAt());
        assertEquals(UTC, event.getUpdatedAt());
    }

    @ParameterizedTest
    @CsvSource({"0, 9001, 活动", "7, -1, 活动", "7, 9001,", "7, 9001, ' '"})
    void reservationWriterRejectsInvalidInput(Long userId, Long orderId, String title) {
        assertThrows(BusinessException.class, () -> writer.recordReservationConfirmed(userId, orderId, title));
        verifyNoInteractions(mapper);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void reservationProcessorRejectsMissingTitle(String title) {
        var event = event();
        event.setEventType(OutboxEventType.RESERVATION_CONFIRMED);
        event.setDedupKey("RESERVATION_CONFIRMED:9001");
        event.setPayload(json.writeValueAsString(new ReservationConfirmedPayload(7L, 9001L, title)));
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event);

        assertThrows(IllegalStateException.class, () -> processor.processOne(CLAIM));
        verifyNoInteractions(notifications);
    }

    @Test
    void writer_shouldRejectZeroRowsAndPropagateDatabaseFailure() {
        assertThrows(BusinessException.class, () -> writer.recordWaitlistSuccess(7L, 300L, 9001L, "活动"));
        var error = new DataAccessResourceFailureException("TEST_DB_FAILURE");
        when(mapper.insert(any(OutboxEvent.class))).thenThrow(error);
        assertSame(error, assertThrows(DataAccessResourceFailureException.class,
                () -> writer.recordWaitlistSuccess(7L, 300L, 9001L, "活动")));
    }

    @Test
    void claim_shouldReturnUniqueAttemptOnlyWhenDatabaseGrantsLease() {
        when(mapper.claimForProcessing(eq(ID), anyString(), eq(UTC), eq(UTC.plusSeconds(30))))
                .thenReturn(1, 0);
        var first = processor.claim(ID);
        assertNotNull(first);
        assertEquals(ID, first.eventId());
        assertNotNull(UUID.fromString(first.attemptId()));
        assertNull(processor.claim(ID));

        var tokens = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(2)).claimForProcessing(eq(ID), tokens.capture(), eq(UTC), eq(UTC.plusSeconds(30)));
        assertEquals(first.attemptId(), tokens.getAllValues().getFirst());
        assertNotEquals(tokens.getAllValues().getFirst(), tokens.getAllValues().getLast());
    }

    @Test
    void processor_shouldNotifyBeforeMarkingDone() {
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event());
        when(mapper.markProcessingDone(CLAIM, UTC)).thenReturn(1);
        assertTrue(processor.processOne(CLAIM));
        var order = inOrder(mapper, notifications);
        order.verify(mapper).selectByIdForUpdate(ID);
        order.verify(notifications).createWaitlistSuccess(7L, 300L, 9001L, "摄影活动", UTC);
        order.verify(mapper).markProcessingDone(CLAIM, UTC);
        verifyNoMoreInteractions(mapper, notifications);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "DONE", "DEAD", "expired", "new-attempt", "null-lease"})
    void processor_shouldSkipWithoutNotificationOrFailureRecording(String scenario) {
        var event = event();
        if (scenario.equals("DONE") || scenario.equals("DEAD")) event.setStatus(OutboxEventStatus.valueOf(scenario));
        if (scenario.equals("expired")) event.setProcessingLeaseUntil(UTC);
        if (scenario.equals("null-lease")) event.setProcessingLeaseUntil(null);
        if (scenario.equals("new-attempt")) event.setProcessingAttemptId(UUID.randomUUID().toString());
        when(mapper.selectByIdForUpdate(ID)).thenReturn(scenario.equals("missing") ? null : event);
        assertFalse(processor.processOne(CLAIM));
        verify(mapper).selectByIdForUpdate(ID);
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(notifications);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-json", "null", "missing-fields", "bad-user", "bad-waitlist", "bad-order", "blank-title", "wrong-key", "no-type"})
    void processor_shouldRejectCorruptEventBeforeNotification(String scenario) {
        var event = event();
        switch (scenario) {
            case "invalid-json" -> event.setPayload("{");
            case "null" -> event.setPayload("null");
            case "missing-fields" -> event.setPayload("{}");
            case "bad-user" -> event.setPayload(payload(0L, 300L, 9001L, "活动"));
            case "bad-waitlist" -> event.setPayload(payload(7L, -1L, 9001L, "活动"));
            case "bad-order" -> event.setPayload(payload(7L, 300L, null, "活动"));
            case "blank-title" -> event.setPayload(payload(7L, 300L, 9001L, " "));
            case "wrong-key" -> event.setDedupKey("WAITLIST_SUCCESS:301");
            case "no-type" -> event.setEventType(null);
            default -> throw new IllegalArgumentException(scenario);
        }
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event);
        assertThrows(RuntimeException.class, () -> processor.processOne(CLAIM));
        verify(mapper).selectByIdForUpdate(ID);
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(notifications);
    }

    @Test
    void notificationFailure_shouldNotMarkDone() {
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event());
        var error = new DataAccessResourceFailureException("TEST_DB_FAILURE");
        doThrow(error).when(notifications).createWaitlistSuccess(7L, 300L, 9001L, "摄影活动", UTC);
        assertSame(error, assertThrows(RuntimeException.class, () -> processor.processOne(CLAIM)));
        verify(mapper, never()).markProcessingDone(any(), any());
    }

    @Test
    void markDoneFailure_shouldPropagateInsteadOfReturningSuccess() {
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event());
        assertThrows(BusinessException.class, () -> processor.processOne(CLAIM));
        verify(notifications).createWaitlistSuccess(7L, 300L, 9001L, "摄影活动", UTC);
    }

    @ParameterizedTest
    @CsvSource({"0,10,PENDING", "1,30,PENDING", "2,60,PENDING", "3,120,PENDING", "4,0,DEAD"})
    void failureRecording_shouldUseBoundedBackoffAndSafeErrorSummary(int old, int delay, String status) {
        var event = event();
        event.setRetryCount(old);
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event);
        when(mapper.markFailure(any(OutboxEvent.class), eq(old), eq(ATTEMPT_ID))).thenReturn(1);
        assertTrue(failures.recordFailure(CLAIM, new IllegalStateException("SECRET_MUST_NOT_BE_STORED")));
        var captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(mapper).markFailure(captor.capture(), eq(old), eq(ATTEMPT_ID));
        var saved = captor.getValue();
        assertEquals(old + 1, saved.getRetryCount());
        assertEquals(OutboxEventStatus.valueOf(status), saved.getStatus());
        assertEquals(UTC.plusSeconds(delay), saved.getNextRetryAt());
        assertEquals(UTC, saved.getUpdatedAt());
        assertEquals("IllegalStateException", saved.getLastError());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "DONE", "DEAD"})
    void failureRecording_shouldNeverReviveFinishedEvent(String status) {
        var event = event();
        if (!status.equals("missing")) event.setStatus(OutboxEventStatus.valueOf(status));
        when(mapper.selectByIdForUpdate(ID)).thenReturn(status.equals("missing") ? null : event);
        assertFalse(failures.recordFailure(CLAIM, new IllegalStateException()));
        verify(mapper).selectByIdForUpdate(ID);
        verifyNoMoreInteractions(mapper);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 5})
    void failureRecording_shouldRejectInvalidCounter(Integer count) {
        var event = event();
        event.setRetryCount(count);
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event);
        assertThrows(BusinessException.class, () -> failures.recordFailure(CLAIM, new IllegalStateException()));
        verify(mapper, never()).markFailure(any(), anyInt(), anyString());
    }

    @Test
    void failureRecording_shouldRejectFailedUpdate() {
        when(mapper.selectByIdForUpdate(ID)).thenReturn(event());
        assertThrows(BusinessException.class, () -> failures.recordFailure(CLAIM, new IllegalStateException()));
    }

    private String payload(Long user, Long waitlist, Long order, String title) {
        return json.writeValueAsString(new WaitlistSuccessPayload(user, waitlist, order, title));
    }

    private OutboxEvent event() {
        var event = new OutboxEvent();
        event.setId(ID);
        event.setEventType(OutboxEventType.WAITLIST_SUCCESS);
        event.setDedupKey("WAITLIST_SUCCESS:300");
        event.setPayload(payload(7L, 300L, 9001L, "摄影活动"));
        event.setStatus(OutboxEventStatus.PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(UTC);
        event.setProcessingAttemptId(ATTEMPT_ID);
        event.setProcessingLeaseUntil(UTC.plusSeconds(30));
        event.setCreatedAt(UTC);
        return event;
    }
}
