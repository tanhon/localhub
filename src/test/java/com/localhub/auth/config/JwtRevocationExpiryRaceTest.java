package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import com.localhub.auth.service.TokenRevocationService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jwt.*;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 推进注入时钟模拟查询等待，不用sleep，专门验证返回认证结果前的第二次时间检查 */
class JwtRevocationExpiryRaceTest {
    private static final Instant EXPIRY = Instant.parse("2026-10-30T02:15:00Z");
    private static final String JTI = "c13a4bb0-95fa-4086-85b9-548573559102";

    @ParameterizedTest
    @ValueSource(longs = {1, 61})
    void tokenExpiringDuringLookup_shouldBeRejectedEvenWhenRevocationRecordIsAbsent(long secondsAfterExpiry) {
        Fixture fixture = fixture();
        when(fixture.revocations.isRevoked(JTI)).thenAnswer(invocation -> {
            // 模拟查询等待跨过到期时间，61 秒时也已超过撤销键保留时间。
            fixture.currentTime.set(EXPIRY.plusSeconds(secondsAfterExpiry));
            return false;
        });

        assertThrows(BadJwtException.class, () -> fixture.decoder.decode(fixture.token));
        verify(fixture.revocations).isRevoked(JTI);
        verifyNoMoreInteractions(fixture.revocations);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void secondTimeCheck_shouldUseSameZeroSkewBoundaryAsCurrentValidator(long secondsAfterExpiry) {
        Fixture fixture = fixture();
        when(fixture.revocations.isRevoked(JTI)).thenAnswer(invocation -> {
            fixture.currentTime.set(EXPIRY.plusSeconds(secondsAfterExpiry));
            return false;
        });

        // 当前7.1.1校验器只在严格晚于exp时拒绝，精确相等不在本轮改变
        assertEquals(JTI, fixture.decoder.decode(fixture.token).getId());
        verify(fixture.revocations).isRevoked(JTI);
        verifyNoMoreInteractions(fixture.revocations);
    }

    private Fixture fixture() {
        AtomicReference<Instant> currentTime = new AtomicReference<>(EXPIRY.minusSeconds(2));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> currentTime.get());
        TokenRevocationService revocations = mock(TokenRevocationService.class);
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String secret = Base64.getEncoder().encodeToString(bytes);
        JwtConfiguration configuration = new JwtConfiguration();
        var decoder = configuration.jwtDecoder(secret, clock, revocations, mock(AppUserMapper.class));
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").audience(List.of("localhub-api"))
                .subject("7").id(JTI).issuedAt(EXPIRY.minusSeconds(900)).expiresAt(EXPIRY).build();
        String token = configuration.jwtEncoder(secret).encode(JwtEncoderParameters.from(claims)).getTokenValue();
        return new Fixture(currentTime, revocations, decoder, token);
    }

    /** 仅聚合本用例依赖，不作为可打印凭据的数据对象 */
    private static final class Fixture {
        private final AtomicReference<Instant> currentTime;
        private final TokenRevocationService revocations;
        private final JwtDecoder decoder;
        private final String token;

        private Fixture(
                AtomicReference<Instant> currentTime,
                TokenRevocationService revocations,
                JwtDecoder decoder,
                String token
        ) {
            this.currentTime = currentTime;
            this.revocations = revocations;
            this.decoder = decoder;
            this.token = token;
        }
    }
}
