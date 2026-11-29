package com.localhub.auth.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证撤销记录的输入边界、过期时间和 Redis 故障传播。 */
@ExtendWith(MockitoExtension.class)
class TokenRevocationServiceImplTest {
    private static final String JTI = "c13a4bb0-95fa-4086-85b9-548573559102";
    private static final String READY = "localhub:auth:{auth-revocation}:ready";
    private static final String KEY = "localhub:auth:{auth-revocation}:revoked:" + JTI;
    private static final List<String> LOOKUP_KEYS = List.of(READY, KEY);
    private static final Instant NOW = Instant.parse("2026-10-30T02:00:00.123Z");
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> values;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revoke_shouldUseRemainingValidityAndRetentionForBothNewAndExistingKeys(boolean inserted) {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(READY)).thenReturn("1");
        when(values.setIfAbsent(KEY, "1", Duration.ofSeconds(360))).thenReturn(inserted);

        service().revoke(JTI, 7L, NOW.plusSeconds(300));

        verify(values).setIfAbsent(KEY, "1", Duration.ofSeconds(360));
    }

    @Test
    void revoke_shouldNeverWriteAnExpiredOrPermanentKey() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(READY)).thenReturn("1");

        service().revoke(JTI, 7L, NOW.minusSeconds(60));
        service().revoke(JTI, 7L, NOW.minusSeconds(60).plusNanos(1));

        verify(values, times(2)).get(READY);
        verify(values).setIfAbsent(KEY, "1", Duration.ofMillis(1));
        verifyNoMoreInteractions(values);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "not-uuid", "C13A4BB0-95FA-4086-85B9-548573559102",
            "c13a4bb095fa408685b9548573559102", " c13a4bb0-95fa-4086-85b9-548573559102"})
    void invalidId_shouldFailBeforeEitherRedisOperation(String id) {
        assertThrows(IllegalArgumentException.class, () -> service().revoke(id, 7L, NOW));
        assertThrows(IllegalArgumentException.class, () -> service().isRevoked(id));
        verifyNoInteractions(redis);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void revoke_shouldRejectInvalidUser(Long userId) {
        assertThrows(IllegalArgumentException.class, () -> service().revoke(JTI, userId, NOW));
        verifyNoInteractions(redis);
    }

    @Test
    void revoke_shouldRejectMissingExpiry() {
        assertThrows(IllegalArgumentException.class, () -> service().revoke(JTI, 7L, null));
        verifyNoInteractions(redis);
    }

    @Test
    void isRevoked_shouldDistinguishPresentAndMissingRecord() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(LOOKUP_KEYS))
                .thenReturn(Arrays.asList("1", null))
                .thenReturn(List.of("1", "1"));
        assertFalse(service().isRevoked(JTI));
        assertTrue(service().isRevoked(JTI));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"wrong-marker"})
    void missingOrInvalidReadiness_shouldRejectReadsAndWrites(String readiness) {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(READY)).thenReturn(readiness);
        when(values.multiGet(LOOKUP_KEYS)).thenReturn(Arrays.asList(readiness, null));

        assertThrows(DataAccessResourceFailureException.class, () -> service().isRevoked(JTI));
        assertThrows(DataAccessResourceFailureException.class,
                () -> service().revoke(JTI, 7L, NOW.plusSeconds(900)));
        verify(values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void queryFailure_shouldPropagateInsteadOfTreatingTokenAsValid() {
        when(redis.opsForValue()).thenReturn(values);
        var failure = new DataAccessResourceFailureException("TEST_REDIS_UNAVAILABLE");
        when(values.multiGet(LOOKUP_KEYS)).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () -> service().isRevoked(JTI)));
    }

    @Test
    void writeFailure_shouldPropagateInsteadOfReportingSuccessfulLogout() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(READY)).thenReturn("1");
        var failure = new DataAccessResourceFailureException("TEST_REDIS_UNAVAILABLE");
        when(values.setIfAbsent(KEY, "1", Duration.ofSeconds(960))).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> service().revoke(JTI, 7L, NOW.plusSeconds(900))));
    }

    private TokenRevocationServiceImpl service() {
        return new TokenRevocationServiceImpl(redis, Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
