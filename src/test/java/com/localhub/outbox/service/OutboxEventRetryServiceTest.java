package com.localhub.outbox.service;

import java.time.temporal.ChronoUnit;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.*;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxEventRetryLogMapper;
import com.localhub.outbox.service.impl.OutboxEventRetryServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

import java.time.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证人工重试规则与调用顺序，真实回滚和并发由MySQL测试验证 */
class OutboxEventRetryServiceTest {
    private static final UUID EVENT = UUID.fromString("00f63ef8-7f93-4639-99dd-eacb52c6356a");
    private static final UUID REQUEST = UUID.fromString("25aba806-35b2-482c-9348-8b8343926df5");
    private static final Instant NOW = Instant.parse("2026-11-02T02:00:00.123456Z");
    private final OutboxEventMapper events = mock(OutboxEventMapper.class);
    private final OutboxEventRetryLogMapper logs = mock(OutboxEventRetryLogMapper.class);
    private final OutboxEventRetryService service = new OutboxEventRetryServiceImpl(events, logs,
            Clock.fixed(NOW, ZoneId.of("Asia/Shanghai")));

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void invalidOperator_shouldRejectWithoutDatabaseAccess(Long operator) {
        assertCode(ErrorCode.UNAUTHORIZED, () -> service.retryDeadEvent(operator, EVENT, request()));
        verifyNoInteractions(events, logs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"event", "request", "requestId", "reason-null", "reason-blank", "reason-long"})
    void invalidInput_shouldRejectWithoutDatabaseAccess(String scenario) {
        var input = scenario.equals("request") ? null : new RetryOutboxEventRequest(
                scenario.equals("requestId") ? null : REQUEST,
                switch (scenario) {
                    case "reason-null" -> null;
                    case "reason-blank" -> "   ";
                    case "reason-long" -> "x".repeat(201);
                    default -> "已排查";
                });
        assertCode(ErrorCode.BAD_REQUEST, () -> service.retryDeadEvent(7L,
                scenario.equals("event") ? null : EVENT, input));
        verifyNoInteractions(events, logs);
    }

    @Test
    void absentEvent_shouldReturn404WithoutAudit() {
        assertCode(ErrorCode.NOT_FOUND, () -> service.retryDeadEvent(7L, EVENT, request()));
        verifyNoInteractions(logs);
    }

    @ParameterizedTest
    @EnumSource(value = OutboxEventStatus.class, names = "DEAD", mode = EnumSource.Mode.EXCLUDE)
    void newRequestForNonDeadEvent_shouldNotInsertOrRestore(OutboxEventStatus state) {
        var event = event();
        event.setStatus(state);
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event);
        assertCode(ErrorCode.CONFLICT, () -> service.retryDeadEvent(7L, EVENT, request()));
        verify(logs).selectById(REQUEST.toString());
        verifyNoMoreInteractions(logs);
        verify(events, never()).restoreDeadForRetry(anyString(), any());
    }

    @Test
    void newDeadRequest_shouldSaveOriginalFailureAndUtcMillisBeforeRestoring() {
        var event = event();
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event);
        when(logs.insert(any(OutboxEventRetryLog.class))).thenReturn(1);
        when(events.restoreDeadForRetry(eq(EVENT.toString()), any())).thenReturn(1);

        service.retryDeadEvent(7L, EVENT, new RetryOutboxEventRequest(REQUEST, "  已排查  "));

        var capture = ArgumentCaptor.forClass(OutboxEventRetryLog.class);
        var order = inOrder(events, logs);
        order.verify(events).selectByIdForUpdate(EVENT.toString());
        order.verify(logs).selectById(REQUEST.toString());
        order.verify(logs).insert(capture.capture());
        var utc = LocalDateTime.ofInstant(NOW.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
        order.verify(events).restoreDeadForRetry(EVENT.toString(), utc);
        order.verifyNoMoreInteractions();
        var saved = capture.getValue();
        assertAll(() -> assertEquals(REQUEST.toString(), saved.getId()),
                () -> assertEquals(EVENT.toString(), saved.getEventId()),
                () -> assertEquals(7L, saved.getOperatorId()),
                () -> assertEquals("已排查", saved.getReason()),
                () -> assertEquals(OutboxEventRetryAction.EVENT_RETRY, saved.getAction()),
                () -> assertEquals(5, saved.getPreviousRetryCount()),
                () -> assertEquals("IllegalStateException", saved.getPreviousError()),
                () -> assertEquals(utc, saved.getCreatedAt()));
    }

    @ParameterizedTest
    @EnumSource(OutboxEventStatus.class)
    void identicalRecordedRequest_shouldNotRestoreAgainEvenWhenDeadAgain(OutboxEventStatus state) {
        var event = event();
        event.setStatus(state);
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event);
        when(logs.selectById(REQUEST.toString())).thenReturn(existing());
        assertDoesNotThrow(() -> service.retryDeadEvent(7L, EVENT, request()));
        verify(events).selectByIdForUpdate(EVENT.toString());
        verify(logs).selectById(REQUEST.toString());
        verifyNoMoreInteractions(events, logs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"event", "operator", "reason", "action"})
    void reusedRequestIdWithDifferentContent_shouldReturn409(String scenario) {
        var existing = existing();
        switch (scenario) {
            case "event" -> existing.setEventId(UUID.randomUUID().toString());
            case "operator" -> existing.setOperatorId(8L);
            case "action" -> existing.setAction(OutboxEventRetryAction.PUBLICATION_RETRY);
            default -> existing.setReason("不同理由");
        }
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event());
        when(logs.selectById(REQUEST.toString())).thenReturn(existing);
        assertCode(ErrorCode.CONFLICT, () -> service.retryDeadEvent(7L, EVENT, request()));
        verify(events, never()).restoreDeadForRetry(anyString(), any());
        verify(logs, never()).insert(any(OutboxEventRetryLog.class));
    }

    @Test
    void publicationRetryDoesNotReplayARecoveryRequest() {
        var existing = existing();
        existing.setAction(OutboxEventRetryAction.DEAD_LETTER_RECOVERY);
        when(events.selectPublicationForUpdate(EVENT.toString())).thenReturn(event());
        when(logs.selectById(REQUEST.toString())).thenReturn(existing);

        assertCode(ErrorCode.CONFLICT, () -> service.retryDeadPublication(7L, EVENT, request()));
        verify(events, never()).restoreDeadPublication(anyString(), any());
        verify(logs, never()).insert(any(OutboxEventRetryLog.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero", "duplicate", "database"})
    void auditFailure_shouldNeverContinueToRestore(String scenario) {
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event());
        var databaseFailure = new DataAccessResourceFailureException("TEST_DB_FAILURE");
        switch (scenario) {
            case "duplicate" -> when(logs.insert(any(OutboxEventRetryLog.class)))
                    .thenThrow(new DuplicateKeyException("TEST_DUPLICATE"));
            case "database" -> when(logs.insert(any(OutboxEventRetryLog.class))).thenThrow(databaseFailure);
            default -> when(logs.insert(any(OutboxEventRetryLog.class))).thenReturn(0);
        }
        if (scenario.equals("database")) {
            assertSame(databaseFailure, assertThrows(DataAccessResourceFailureException.class,
                    () -> service.retryDeadEvent(7L, EVENT, request())));
        } else {
            assertCode(scenario.equals("duplicate") ? ErrorCode.CONFLICT : ErrorCode.INTERNAL_SERVER_ERROR,
                    () -> service.retryDeadEvent(7L, EVENT, request()));
        }
        verify(events, never()).restoreDeadForRetry(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero", "exception"})
    void restoreFailure_shouldPropagateForTransactionRollback(String scenario) {
        when(events.selectByIdForUpdate(EVENT.toString())).thenReturn(event());
        when(logs.insert(any(OutboxEventRetryLog.class))).thenReturn(1);
        if (scenario.equals("exception")) {
            when(events.restoreDeadForRetry(anyString(), any()))
                    .thenThrow(new DataAccessResourceFailureException("TEST_RESTORE_FAILURE"));
            assertThrows(DataAccessResourceFailureException.class,
                    () -> service.retryDeadEvent(7L, EVENT, request()));
        } else {
            assertCode(ErrorCode.CONFLICT, () -> service.retryDeadEvent(7L, EVENT, request()));
        }
    }

    private RetryOutboxEventRequest request() { return new RetryOutboxEventRequest(REQUEST, "已排查"); }

    private OutboxEvent event() {
        var event = new OutboxEvent();
        event.setId(EVENT.toString());
        event.setStatus(OutboxEventStatus.DEAD);
        event.setRetryCount(5);
        event.setLastError("IllegalStateException");
        return event;
    }

    private OutboxEventRetryLog existing() {
        var log = new OutboxEventRetryLog();
        log.setId(REQUEST.toString());
        log.setEventId(EVENT.toString());
        log.setOperatorId(7L);
        log.setReason("已排查");
        log.setAction(OutboxEventRetryAction.EVENT_RETRY);
        return log;
    }

    private static void assertCode(ErrorCode code, Executable action) {
        assertEquals(code, assertThrows(BusinessException.class, action).getErrorCode());
    }
}
