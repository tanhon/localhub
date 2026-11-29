package com.localhub.hotreservation.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.dto.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotAdmissionCache.Admission;
import com.localhub.hotreservation.service.HotAdmissionCache.AdmissionStatus;
import com.localhub.hotreservation.service.HotPublishQueueCache;

import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.UUID;

/** 受理确认、未知结果及 Redis 丢失后的业务身份绑定。 */
class HotReservationServiceImplTest {
    HotAdmissionCache admissionCache = mock(HotAdmissionCache.class);
    HotPublishQueueCache publishQueue = mock(HotPublishQueueCache.class);
    HotReservationMapper mapper = mock(HotReservationMapper.class);
    HotCommandLog log = mock(HotCommandLog.class);
    HotReservationServiceImpl service;
    String id = UUID.randomUUID().toString();
    HotCommandRequest request = new HotCommandRequest(id, HotCommand.Kind.RESERVE, null);
    HotCommand command = new HotCommand(5371, id, 10, 0L, HotCommand.Kind.RESERVE, null, 1, 1000, 6000);

    @BeforeEach
    void setup() {
        var config = new HotReservationProperties();
        config.setEnabled(true);
        service = new HotReservationServiceImpl(config, admissionCache, publishQueue, mapper, log);
    }

    @Test
    void missingPublisherConfirm_shouldKeepUnknownAndNeverRelease() {
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0));
        when(admissionCache.admit(5371, 10, 0L, request, true, 1)).thenReturn(new Admission(AdmissionStatus.NEW, command));
        assertEquals("UNKNOWN", service.submit(5371, 10, 0L, request).status());
        verify(publishQueue, never()).markAccepted(any());
        verify(publishQueue).deferInitialPublish(command);
        verifyNoMoreInteractions(publishQueue);
    }

    @Test
    void confirmedPublish_shouldRemainAcceptedEvenWhenRedisCallbackFails() {
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0));
        when(admissionCache.admit(5371, 10, 0L, request, true, 1)).thenReturn(new Admission(AdmissionStatus.NEW, command));
        when(log.publish(command)).thenReturn(true);
        doThrow(new DataAccessResourceFailureException("Redis unavailable"))
                .when(publishQueue)
                .markAccepted(command);
        assertEquals("ACCEPTED", service.submit(5371, 10, 0L, request).status());
    }

    @Test
    void durableResult_shouldSurviveCacheLossAndRejectOtherIdentity() {
        when(mapper.selectResult(5371, id))
                .thenReturn(
                        new HotResult(
                                5371,
                                id,
                                10,
                                "RESERVE",
                                null,
                                1,
                                0,
                                "SUCCEEDED",
                                null,
                                20L,
                                99,
                                0));
        assertEquals(20L, service.submit(5371, 10, 0L, request).businessId());
        assertThrows(BusinessException.class, () -> service.submit(5371, 11, 0L, request));
        verifyNoInteractions(admissionCache, publishQueue, log);
    }

    @Test
    void internalCommand_shouldNeverBeAcceptedFromUser() {
        assertThrows(
                BusinessException.class,
                () ->
                        service.submit(
                                5371,
                                10,
                                0L,
                                new HotCommandRequest(id, HotCommand.Kind.BARRIER, null)));
        verifyNoInteractions(mapper, admissionCache, publishQueue, log);
    }

    @Test
    void queryWithoutCacheOrDatabaseResult_shouldRemainUnknown() {
        assertEquals("UNKNOWN", service.query(5371, 10, id).status());
    }

    @Test
    void existingRequestDoesNotStartAnotherPublish() {
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0));
        when(admissionCache.admit(5371, 10, 0L, request, true, 1)).thenReturn(new Admission(AdmissionStatus.EXISTING, command));
        when(admissionCache.accepted(5371, id)).thenReturn(false, true);

        assertEquals("UNKNOWN", service.submit(5371, 10, 0L, request).status());
        assertEquals("ACCEPTED", service.submit(5371, 10, 0L, request).status());
        verifyNoInteractions(log);
    }

    @Test
    void settledMarkerRechecksBindingAgainstCommittedResult() {
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0));
        when(admissionCache.admit(5371, 11, 0L, request, true, 1)).thenReturn(new Admission(AdmissionStatus.SETTLED, null));
        when(mapper.selectResult(5371, id)).thenReturn(null, new HotResult(
                5371, id, 10, "RESERVE", null, 1, 0, "SUCCEEDED", null, 20L, 99, 0));

        assertEquals(ErrorCode.CONFLICT, assertThrows(BusinessException.class,
                () -> service.submit(5371, 11, 0L, request)).getErrorCode());
        verifyNoInteractions(log);
    }

    @Test
    void changedGenerationRechecksStateBeforeResult() {
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0),
                new HotState(5371, HotSessionPhase.READY, 2, 2, 0, null, 0));
        when(admissionCache.admit(5371, 10, 0L, request, true, 1)).thenReturn(new Admission(AdmissionStatus.GENERATION_CHANGED, null));
        when(mapper.selectResult(5371, id)).thenReturn(null, new HotResult(
                5371, id, 10, "RESERVE", null, 1, 0, "SUCCEEDED", null, 20L, 99, 0));

        assertEquals(20L, service.submit(5371, 10, 0L, request).businessId());
        var reads = inOrder(mapper, admissionCache);
        reads.verify(mapper).selectState(5371);
        reads.verify(mapper).selectResult(5371, id);
        reads.verify(admissionCache).admit(5371, 10, 0L, request, true, 1);
        reads.verify(mapper).selectState(5371);
        reads.verify(mapper).selectResult(5371, id);
        verifyNoInteractions(log);
    }

    @Test
    void queryRejectsInvalidIdentityAndUuidBeforeStorageReads() {
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(BusinessException.class,
                () -> service.query(5371, 0, id)).getErrorCode());
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(BusinessException.class,
                () -> service.query(5371, 10, "12345678-1234-1234-1234-123456789ABC")).getErrorCode());
        verifyNoInteractions(mapper, admissionCache, publishQueue, log);
    }
}
