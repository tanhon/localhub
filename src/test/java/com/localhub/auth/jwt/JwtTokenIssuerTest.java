package com.localhub.auth.jwt;

import java.util.UUID;
import com.localhub.user.domain.SystemRole;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 只验证新签发组件的行为，不重跑配置测试、不启动Spring或连接数据库
 *
 * <p>使用临时密钥和固定时钟，不读取私有配置，也不输出令牌或密钥
 */
@ExtendWith(MockitoExtension.class)
class JwtTokenIssuerTest {
    private static final Instant ISSUED_AT = Instant.parse("2026-10-27T08:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(ISSUED_AT, ZoneOffset.UTC);
    private static final Duration EXPECTED_TTL = Duration.ofMinutes(15);

    @Mock
    private JwtEncoder jwtEncoder;

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void issueAccessToken_shouldRejectInvalidUserIdBeforeReadingClockOrSigning(Long userId) {
        Clock clock = mock(Clock.class);
        JwtTokenIssuer issuer = new JwtTokenIssuer(jwtEncoder, clock);

        assertThrows(IllegalArgumentException.class, () -> issuer.issueAccessToken(userId, SystemRole.USER, 0L));

        verifyNoInteractions(clock, jwtEncoder);
    }

    @ParameterizedTest
    @ValueSource(longs = {7, Long.MAX_VALUE})
    void issueAccessToken_shouldBuildClaimsFromVerifiedUserIdAndInjectedClock(long userId) {
        Jwt signedJwt = mock(Jwt.class);
        when(jwtEncoder.encode(any(JwtEncoderParameters.class))).thenReturn(signedJwt);
        JwtTokenIssuer issuer = new JwtTokenIssuer(jwtEncoder, FIXED_CLOCK);

        Jwt result = issuer.issueAccessToken(userId, SystemRole.USER, 0L);

        ArgumentCaptor<JwtEncoderParameters> captor = ArgumentCaptor.forClass(JwtEncoderParameters.class);
        verify(jwtEncoder).encode(captor.capture());
        JwtClaimsSet claims = captor.getValue().getClaims();
        assertAll(
                () -> assertSame(signedJwt, result),
                () -> assertEquals(Long.toString(userId), claims.getSubject()),
                () -> assertEquals("localhub", claims.getClaimAsString("iss")),
                () -> assertEquals(List.of("localhub-api"), claims.getAudience()),
                () -> assertEquals(List.of("USER"), claims.getClaimAsStringList("roles")),
                () -> assertEquals(ISSUED_AT, claims.getIssuedAt()),
                () -> assertEquals(ISSUED_AT.plus(EXPECTED_TTL), claims.getExpiresAt()),
                () -> assertEquals(EXPECTED_TTL,
                        Duration.between(claims.getIssuedAt(), claims.getExpiresAt()))
        );
        verifyNoMoreInteractions(jwtEncoder);
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void adminRole_shouldProduceVerifiableJwtContainingOnlyExpectedClaims(SystemRole role) {
        byte[] keyBytes = randomKey();
        JwtTokenIssuer issuer = new JwtTokenIssuer(encoder(keyBytes), FIXED_CLOCK);

        Jwt signedJwt = issuer.issueAccessToken(7L, role, 0L);
        Jwt decoded = decoder(keyBytes, ISSUED_AT).decode(signedJwt.getTokenValue());

        assertAll(
                () -> assertEquals("HS256", decoded.getHeaders().get("alg")),
                () -> assertEquals("7", decoded.getSubject()),
                () -> assertEquals("localhub", decoded.getClaimAsString("iss")),
                () -> assertEquals(List.of("localhub-api"), decoded.getAudience()),
                () -> assertEquals(List.of(role.name()), decoded.getClaimAsStringList("roles")),
                () -> assertEquals(ISSUED_AT, decoded.getIssuedAt()),
                () -> assertEquals(ISSUED_AT.plus(EXPECTED_TTL), decoded.getExpiresAt()),
                // 只包含基础声明和数据库角色，不放密码、密码哈希或整个用户实体
                () -> assertEquals(Set.of("iss", "sub", "aud", "iat", "exp", "roles", "jti", "auth_version"),
                        decoded.getClaims().keySet())
        );
    }

    @Test
    void adminRole_shouldRejectMissingRoleBeforeReadingClockOrSigning() {
        Clock clock = mock(Clock.class);
        JwtTokenIssuer issuer = new JwtTokenIssuer(jwtEncoder, clock);

        assertThrows(IllegalArgumentException.class, () -> issuer.issueAccessToken(7L, null, 0L));

        verifyNoInteractions(clock, jwtEncoder);
    }

    @Test
    void issueAccessToken_shouldKeepResponseTimesEqualToSerializedClaimsWithFractionalClock() {
        byte[] keyBytes = randomKey();
        Clock fractionalClock = Clock.fixed(ISSUED_AT.plusNanos(123_456_789), ZoneOffset.UTC);
        JwtTokenIssuer issuer = new JwtTokenIssuer(encoder(keyBytes), fractionalClock);

        Jwt signedJwt = issuer.issueAccessToken(7L, SystemRole.USER, 0L);
        Jwt decoded = decoder(keyBytes, ISSUED_AT).decode(signedJwt.getTokenValue());

        assertAll(
                () -> assertEquals(ISSUED_AT, signedJwt.getIssuedAt()),
                () -> assertEquals(decoded.getIssuedAt(), signedJwt.getIssuedAt()),
                () -> assertEquals(decoded.getExpiresAt(), signedJwt.getExpiresAt())
        );
    }

    @Test
    void issueAccessToken_shouldProduceTokenRejectedAfterItsDeclaredExpiration() {
        byte[] keyBytes = randomKey();
        JwtTokenIssuer issuer = new JwtTokenIssuer(encoder(keyBytes), FIXED_CLOCK);
        String token = issuer.issueAccessToken(7L, SystemRole.USER, 0L).getTokenValue();
        Instant expiresAt = ISSUED_AT.plus(EXPECTED_TTL);

        assertDoesNotThrow(() -> decoder(keyBytes, expiresAt.minusSeconds(1)).decode(token));
        assertThrows(JwtException.class,
                () -> decoder(keyBytes, expiresAt.plusSeconds(1)).decode(token));
    }

    @Test
    void issueAccessToken_shouldPropagateSigningFailureWithoutReturningFallbackToken() {
        JwtEncodingException failure = new JwtEncodingException("TEST_SIGNING_FAILURE");
        when(jwtEncoder.encode(any(JwtEncoderParameters.class))).thenThrow(failure);
        JwtTokenIssuer issuer = new JwtTokenIssuer(jwtEncoder, FIXED_CLOCK);

        assertSame(failure,
                assertThrows(JwtEncodingException.class, () -> issuer.issueAccessToken(7L, SystemRole.USER, 0L)));
        verify(jwtEncoder).encode(any(JwtEncoderParameters.class));
        verifyNoMoreInteractions(jwtEncoder);
    }

    @Test
    void issueAccessToken_shouldGiveSameUserDistinctIdsEvenWithinSameSecond() {
        byte[] key = randomKey();
        JwtTokenIssuer issuer = new JwtTokenIssuer(encoder(key), FIXED_CLOCK);
        Jwt first = issuer.issueAccessToken(7L, SystemRole.USER, 0L);
        Jwt second = issuer.issueAccessToken(7L, SystemRole.USER, 0L);
        Jwt verified = decoder(key, ISSUED_AT).decode(first.getTokenValue());

        assertAll(
                () -> assertEquals(UUID.fromString(first.getId()).toString(), first.getId()),
                () -> assertEquals(first.getId(), verified.getId()),
                () -> assertNotEquals(first.getId(), second.getId()),
                () -> assertFalse(first.getTokenValue().equals(second.getTokenValue())),
                () -> assertEquals(first.getIssuedAt(), second.getIssuedAt()),
                () -> assertEquals(first.getExpiresAt(), second.getExpiresAt())
        );
    }

    private JwtEncoder encoder(byte[] keyBytes) {
        // 为本次组件测试提供真实签名依赖，不重新验证JwtConfiguration的配置分支
        return NimbusJwtEncoder.withSecretKey(new SecretKeySpec(keyBytes, "HmacSHA256"))
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    private NimbusJwtDecoder decoder(byte[] keyBytes, Instant validationTime) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder
                .withSecretKey(new SecretKeySpec(keyBytes, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // 仅在测试中注册时间校验器，不代表业务HTTP请求已经接入验签或过期检查
        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(Duration.ZERO);
        timestampValidator.setClock(Clock.fixed(validationTime, ZoneOffset.UTC));
        decoder.setJwtValidator(timestampValidator);
        return decoder;
    }

    private byte[] randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
