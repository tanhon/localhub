package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.exception.HotAdmissionRejectedException;
import com.localhub.hotreservation.service.HotAdmissionCache.Admission;
import com.localhub.hotreservation.service.HotAdmissionCache.AdmissionStatus;
import com.localhub.hotreservation.service.HotPublishQueueCache.PublishQueueStats;
import com.localhub.hotreservation.service.HotPublishQueueCache.PublishRetry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HotRedisCacheTest {
    private static final String REQUEST_ID = "12345678-1234-1234-1234-123456789abc";
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final HotReservationProperties properties = new HotReservationProperties();
    private final HotCommand command = new HotCommand(
            7, REQUEST_ID, 19, 0L, HotCommand.Kind.CANCEL_RESERVATION, 9L, 3, 1000, 6432);

    @Test
    void admissionPreservesArgumentsAndDistinguishesLuaOutcomes() {
        properties.setPublishWindowMs(5432);
        properties.setMaxPending(25);
        HotAdmissionCacheImpl admission = new HotAdmissionCacheImpl(redis, json, properties);
        var request = new HotCommandRequest(REQUEST_ID, HotCommand.Kind.CANCEL_RESERVATION, 9L);
        String body = json.writeValueAsString(command);
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(HotRedisSupport.keys(7)),
                eq(REQUEST_ID), eq("19"), eq("CANCEL_RESERVATION"), eq("9"), eq("7"),
                eq("5432"), eq("25"), eq("1"), eq("0"), eq("3"), eq("4250")))
                .thenReturn("NEW:" + body, "EXISTING:" + body, "SETTLED", "GENERATION_CHANGED",
                        "BUSY", "UNAVAILABLE", "FULL", "WAITLIST_FIRST", "USER_PENDING", "CLOSED", "unexpected", null);

        assertEquals(new Admission(AdmissionStatus.NEW, command), admission.admit(7, 19, 0, request, true, 3));
        assertEquals(new Admission(AdmissionStatus.EXISTING, command), admission.admit(7, 19, 0, request, true, 3));
        assertEquals(new Admission(AdmissionStatus.SETTLED, null), admission.admit(7, 19, 0, request, true, 3));
        assertEquals(new Admission(AdmissionStatus.GENERATION_CHANGED, null), admission.admit(7, 19, 0, request, true, 3));
        assertRejected(admission, request, "BUSY", ErrorCode.SERVICE_UNAVAILABLE);
        assertRejected(admission, request, "UNAVAILABLE", ErrorCode.SERVICE_UNAVAILABLE);
        for (String raw : new String[]{"FULL", "WAITLIST_FIRST", "USER_PENDING", "CLOSED", "unexpected", null}) {
            assertRejected(admission, request, raw, ErrorCode.CONFLICT);
        }
    }

    private static void assertRejected(HotAdmissionCacheImpl admission, HotCommandRequest request,
                                       String raw, ErrorCode code) {
        HotAdmissionRejectedException rejected = assertThrows(HotAdmissionRejectedException.class,
                () -> admission.admit(7, 19, 0, request, true, 3));
        assertEquals(code, rejected.getErrorCode());
        assertEquals("热点申请未受理：" + raw, rejected.getMessage());
    }

    @Test
    void retryClaimUsesTheSameLeaseAndKeepsTheAttemptFence() {
        HotPublishQueueCacheImpl queue = new HotPublishQueueCacheImpl(redis, json, properties);
        when(redis.execute(ArgumentMatchers.<RedisScript<List>>any(), eq(HotRedisSupport.keys(7)), eq("3"), eq("4250")))
                .thenReturn(List.of()).thenReturn(List.of(json.writeValueAsString(command), 2L));

        assertNull(queue.claimDuePublish(7, 3));
        assertEquals(new PublishRetry(command, 2), queue.claimDuePublish(7, 3));
    }

    @Test
    void publishStatsDistinguishMissingEmptyAndPartiallyKnownQueues() {
        HotPublishQueueCacheImpl queue = new HotPublishQueueCacheImpl(redis, json, properties);
        when(redis.execute(ArgumentMatchers.<RedisScript<List>>any(), eq(HotRedisSupport.keys(7)), eq("3"), eq("1")))
                .thenReturn(List.of())
                .thenReturn(List.of(0L, 0L))
                .thenReturn(List.of(4L, 2L, 250L, REQUEST_ID, "2"))
                .thenReturn(List.of(4L, 2L, 250L, REQUEST_ID, "-1"))
                .thenReturn(List.of(4L, 2L, 250L, REQUEST_ID, "invalid"));

        assertNull(queue.pendingPublishStats(7, 3));
        assertEquals(new PublishQueueStats(0, null, null, null, 0L), queue.pendingPublishStats(7, 3));
        assertEquals(new PublishQueueStats(4, 250L, REQUEST_ID, 2L, 2L), queue.pendingPublishStats(7, 3));
        assertEquals(new PublishQueueStats(4, 250L, REQUEST_ID, null, 2L), queue.pendingPublishStats(7, 3));
        assertEquals(new PublishQueueStats(4, 250L, REQUEST_ID, null, 2L), queue.pendingPublishStats(7, 3));
    }
}
