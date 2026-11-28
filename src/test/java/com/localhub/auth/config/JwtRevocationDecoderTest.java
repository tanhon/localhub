package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import com.localhub.auth.service.impl.TokenRevocationServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.*;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实验签配置和撤销服务验证认证次序，模拟 Redis 响应。 */
class JwtRevocationDecoderTest {
    private static final String JTI = "c13a4bb0-95fa-4086-85b9-548573559102";
    private static final Instant NOW = Instant.parse("2026-10-30T02:00:00Z");
    private static final List<String> LOOKUP_KEYS = List.of(
            "localhub:auth:{auth-revocation}:ready",
            "localhub:auth:{auth-revocation}:revoked:" + JTI
    );
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JwtConfiguration configuration = new JwtConfiguration();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final String secret = newSecret();
    private final JwtEncoder encoder = configuration.jwtEncoder(secret);
    private final JwtDecoder decoder = configuration.jwtDecoder(secret, clock,
            new TokenRevocationServiceImpl(redis, clock), mock(AppUserMapper.class));

    @BeforeEach
    void setupRedis() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void validToken_shouldQueryItsOwnIdAfterSignatureAndClaimsValidation() {
        when(values.multiGet(LOOKUP_KEYS)).thenReturn(Arrays.asList("1", null));
        assertEquals(JTI, decoder.decode(sign(claims())).getId());
        verify(values).multiGet(LOOKUP_KEYS);
        verifyNoMoreInteractions(values);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "blank", "malformed", "uppercase", "number"})
    void invalidId_shouldBeRejectedBeforeRedisAccess(String scenario) {
        var claims = claims();
        switch (scenario) {
            case "missing" -> claims.claims(map -> map.remove("jti"));
            case "blank" -> claims.id(" ");
            case "malformed" -> claims.id("not-uuid");
            case "uppercase" -> claims.id(JTI.toUpperCase(Locale.ROOT));
            case "number" -> claims.claim("jti", 7);
            default -> throw new IllegalArgumentException(scenario);
        }
        String token = sign(claims);
        assertThrows(BadJwtException.class, () -> decoder.decode(token));
        verifyNoInteractions(redis, values);
    }

    @Test
    void revokedToken_shouldBeRejected() {
        when(values.multiGet(LOOKUP_KEYS)).thenReturn(List.of("1", "1"));
        String token = sign(claims());
        assertThrows(BadJwtException.class, () -> decoder.decode(token));
        verify(values).multiGet(LOOKUP_KEYS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"expired", "wrong-issuer", "wrong-signature"})
    void invalidToken_shouldNeverReachRedis(String scenario) {
        var claims = claims();
        if (scenario.equals("expired")) claims.expiresAt(NOW.minusSeconds(1));
        if (scenario.equals("wrong-issuer")) claims.issuer("another-issuer");
        JwtEncoder signer = scenario.equals("wrong-signature") ? configuration.jwtEncoder(newSecret()) : encoder;
        String token = signer.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
        assertThrows(BadJwtException.class, () -> decoder.decode(token));
        verifyNoInteractions(redis, values);
    }

    @Test
    void redisFailure_shouldRemainServiceFailureRatherThanInvalidCredentials() {
        var failure = new DataAccessResourceFailureException("TEST_REDIS_UNAVAILABLE");
        when(values.multiGet(LOOKUP_KEYS)).thenThrow(failure);
        String token = sign(claims());
        JwtException actual = assertThrows(JwtException.class, () -> decoder.decode(token));
        assertFalse(actual instanceof BadJwtException);
        assertSame(failure, actual.getCause());
    }

    private JwtClaimsSet.Builder claims() {
        return JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("7").audience(List.of("localhub-api"))
                .id(JTI).issuedAt(NOW.minusSeconds(60)).expiresAt(NOW.plusSeconds(900));
    }

    private String sign(JwtClaimsSet.Builder claims) {
        return encoder.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
    }

    private static String newSecret() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
