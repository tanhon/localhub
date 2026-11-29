package com.localhub.waitlist.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventRetryAction;
import com.localhub.outbox.domain.OutboxEventRetryLog;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxEventRetryLogMapper;
import com.localhub.waitlist.mapper.WaitlistAllocationFailureMapper;
import com.localhub.waitlist.mapper.WaitlistAllocationFailureMapper.RecoverableArchive;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WaitlistAllocationFailureServiceImplTest {
    private static final UUID EVENT = UUID.randomUUID();
    private static final String EVENT_KEY = EVENT.toString();
    private static final RetryOutboxEventRequest REQUEST = new RetryOutboxEventRequest(UUID.randomUUID(), "已排查");
    private static final RecoverableArchive ARCHIVE = new RecoverableArchive(2, "DATABASE_LOCK",
            "CannotAcquireLockException", "delivery_limit");
    private static final LocalDateTime UTC = LocalDateTime.parse("2026-11-29T09:00:00.123");

    private final WaitlistAllocationFailureMapper failures = mock(WaitlistAllocationFailureMapper.class);
    private final OutboxEventMapper events = mock(OutboxEventMapper.class);
    private final OutboxEventRetryLogMapper logs = mock(OutboxEventRetryLogMapper.class);
    private final WaitlistAllocationService allocation = mock(WaitlistAllocationService.class);
    private final WaitlistAllocationFailureServiceImpl service = new WaitlistAllocationFailureServiceImpl(
            failures, events, logs, allocation, JsonMapper.builder().build(),
            Clock.fixed(Instant.parse("2026-11-29T09:00:00.123789Z"), ZoneOffset.ofHours(9)));

    @Test
    void recordsAuditBeforeAllocationAndCompletesEvenWhenNoOneIsPromoted() {
        pendingConfirmed();
        when(failures.selectRecoverableArchive(EVENT_KEY)).thenReturn(ARCHIVE);
        when(logs.insert(any(OutboxEventRetryLog.class))).thenReturn(1);
        when(events.markDone(EVENT_KEY, UTC)).thenReturn(1);

        recover();

        var order = inOrder(events, logs, failures, allocation);
        var capture = ArgumentCaptor.forClass(OutboxEventRetryLog.class);
        order.verify(events).selectPublicationForUpdate(EVENT_KEY);
        order.verify(logs).selectById(REQUEST.requestId().toString());
        order.verify(failures).selectRecoverableArchive(EVENT_KEY);
        order.verify(logs).insert(capture.capture());
        order.verify(allocation).allocateOne(731L);
        order.verify(events).markDone(EVENT_KEY, UTC);
        var audit = capture.getValue();
        assertEquals(OutboxEventRetryAction.DEAD_LETTER_RECOVERY, audit.getAction());
        assertEquals(2, audit.getPreviousRetryCount());
        assertEquals(UTC, audit.getCreatedAt());
        assertTrue(audit.getPreviousError().contains("delivery_limit"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DONE", "READY", "unarchived", "badPayload"})
    void rejectsIneligibleNewRequestBeforeAuditAndAllocation(String scenario) {
        var event = pendingConfirmed();
        switch (scenario) {
            case "DONE" -> event.setStatus(OutboxEventStatus.DONE);
            case "READY" -> event.setPublishStatus(OutboxPublishStatus.READY);
            case "badPayload" -> {
                when(failures.selectRecoverableArchive(EVENT_KEY)).thenReturn(ARCHIVE);
                event.setPayload("{\"sessionId\":\"731\"}");
            }
        }

        assertEquals(ErrorCode.CONFLICT, assertThrows(BusinessException.class, this::recover).getErrorCode());
        verify(logs, never()).insert(any(OutboxEventRetryLog.class));
        verifyNoInteractions(allocation);
    }

    @Test
    void rejectsDuplicateAuditKeyBeforeAllocation() {
        pendingConfirmed();
        when(failures.selectRecoverableArchive(EVENT_KEY)).thenReturn(ARCHIVE);
        when(logs.insert(any(OutboxEventRetryLog.class))).thenThrow(new DuplicateKeyException("请求 ID 已使用"));

        assertEquals(ErrorCode.CONFLICT, assertThrows(BusinessException.class, this::recover).getErrorCode());
        verifyNoInteractions(allocation);
    }

    @Test
    void invalidIdentityAndRequestDoNotReadDatabase() {
        var anonymous = assertThrows(BusinessException.class,
                () -> service.recoverDeadLetteredEvent(0L, EVENT, REQUEST));
        var invalid = assertThrows(BusinessException.class,
                () -> service.recoverDeadLetteredEvent(7L, EVENT, new RetryOutboxEventRequest(null, "已排查")));
        assertEquals(ErrorCode.UNAUTHORIZED, anonymous.getErrorCode());
        assertEquals(ErrorCode.BAD_REQUEST, invalid.getErrorCode());
        verifyNoInteractions(events, failures, logs, allocation);
    }

    private OutboxEvent pendingConfirmed() {
        var event = new OutboxEvent();
        event.setStatus(OutboxEventStatus.PENDING);
        event.setPublishStatus(OutboxPublishStatus.CONFIRMED);
        event.setPayload("{\"sessionId\":731}");
        when(events.selectPublicationForUpdate(EVENT_KEY)).thenReturn(event);
        return event;
    }

    private void recover() {
        service.recoverDeadLetteredEvent(7L, EVENT, REQUEST);
    }
}
