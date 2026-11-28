package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import java.util.UUID;
import com.localhub.auth.service.TokenRevocationService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 验证项目新增的JWT验签配置，不连接数据库、不读取私有密钥
 *
 * <p>各声明错误用例仍有正确签名，用于区分签名校验和声明校验
 */
class JwtDecoderConfigurationTest {

    private static final Instant NOW = Instant.parse("2026-10-27T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final JwtConfiguration configuration = new JwtConfiguration();
    private final TokenRevocationService revocations = mock(TokenRevocationService.class);

    private String secretBase64;
    private JwtEncoder encoder;
    private JwtDecoder decoder;

    @BeforeEach
    void setUp() {
        secretBase64 = Base64.getEncoder().encodeToString(randomKey(32));
        encoder = configuration.jwtEncoder(secretBase64);
        decoder = configuration.jwtDecoder(secretBase64, CLOCK, revocations, mock(AppUserMapper.class));
    }

    @Test
    void jwtDecoder_shouldAcceptValidLocalHubToken() {
        String token = sign(claims());

        Jwt verified = decoder.decode(token);

        assertAll(
                () -> assertEquals("7", verified.getSubject()),
                () -> assertEquals("localhub", verified.getClaimAsString("iss")),
                () -> assertEquals(List.of("localhub-api"), verified.getAudience()),
                () -> assertEquals(NOW.plusSeconds(900), verified.getExpiresAt())
        );
    }

    @Test
    void jwtDecoder_shouldRejectAnotherSigningKey() {
        JwtDecoder otherDecoder = configuration.jwtDecoder(
                Base64.getEncoder().encodeToString(randomKey(32)), CLOCK, revocations, mock(AppUserMapper.class));
        String token = sign(claims());

        assertThrows(JwtException.class, () -> otherDecoder.decode(token));
    }

    @ParameterizedTest
    @ValueSource(longs = {1L, Long.MAX_VALUE})
    void jwtDecoder_shouldAcceptPositiveLongSubject(long userId) {
        String token = sign(claims().subject(Long.toString(userId)));

        assertEquals(Long.toString(userId), decoder.decode(token).getSubject());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0", "-1", "not-a-number", "9223372036854775808", "-9223372036854775809", " 7 "
    })
    void jwtDecoder_shouldRejectSubjectThatCannotBecomePositiveLong(String subject) {
        String token = sign(claims().subject(subject));

        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void jwtDecoder_shouldRejectChangedSubjectWithOriginalSignature() {
        String[] parts = sign(claims()).split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertTrue(payload.contains("\"sub\":\"7\""));
        String changedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                payload.replace("\"sub\":\"7\"", "\"sub\":\"8\"").getBytes(StandardCharsets.UTF_8));
        String changedToken = parts[0] + "." + changedPayload + "." + parts[2];

        assertThrows(JwtException.class, () -> decoder.decode(changedToken));
    }

    @Test
    void jwtDecoder_shouldRejectExpiredTokenWithoutClockLeeway() {
        String token = sign(claims().expiresAt(NOW.minusSeconds(1)));

        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void jwtDecoder_shouldRejectTokenBeforeOptionalNotBeforeTime() {
        String token = sign(claims().notBefore(NOW.plusSeconds(1)));

        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "missing-exp", "missing-iss", "wrong-iss", "missing-aud", "wrong-aud",
            "missing-version", "missing-sub", "empty-sub", "blank-sub"
    })
    void jwtDecoder_shouldRejectInvalidRequiredClaimsEvenWithValidSignature(String scenario) {
        JwtClaimsSet.Builder builder = claims();
        switch (scenario) {
            case "missing-version" -> builder.claims(values -> values.remove("auth_version"));
            case "missing-exp" -> builder.claims(values -> values.remove("exp"));
            case "missing-iss" -> builder.claims(values -> values.remove("iss"));
            case "wrong-iss" -> builder.issuer("another-issuer");
            case "missing-aud" -> builder.claims(values -> values.remove("aud"));
            case "wrong-aud" -> builder.audience(List.of("another-api"));
            case "missing-sub" -> builder.claims(values -> values.remove("sub"));
            case "empty-sub" -> builder.subject("");
            case "blank-sub" -> builder.subject("   ");
            default -> throw new IllegalArgumentException("未知测试场景");
        }
        String token = sign(builder);

        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void jwtDecoder_shouldRejectHs512EvenWhenKeyMatches() {
        byte[] key = randomKey(64);
        JwtEncoder hs512Encoder = NimbusJwtEncoder
                .withSecretKey(new SecretKeySpec(key, "HmacSHA512"))
                .algorithm(MacAlgorithm.HS512).build();
        JwtDecoder hs256Decoder = configuration.jwtDecoder(
                Base64.getEncoder().encodeToString(key), CLOCK, revocations, mock(AppUserMapper.class));
        String token = hs512Encoder.encode(JwtEncoderParameters.from(claims().build())).getTokenValue();

        assertThrows(JwtException.class, () -> hs256Decoder.decode(token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-jwt", "a.b.c"})
    void jwtDecoder_shouldRejectMalformedToken(String token) {
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void jwtDecoder_shouldUseInjectedClockInsteadOfSystemTime() {
        String token = sign(claims());
        JwtDecoder beforeExpiry = configuration.jwtDecoder(secretBase64,
                Clock.fixed(NOW.plusSeconds(899), ZoneOffset.UTC), revocations, mock(AppUserMapper.class));
        JwtDecoder afterExpiry = configuration.jwtDecoder(secretBase64,
                Clock.fixed(NOW.plusSeconds(901), ZoneOffset.UTC), revocations, mock(AppUserMapper.class));

        assertDoesNotThrow(() -> beforeExpiry.decode(token));
        assertThrows(JwtException.class, () -> afterExpiry.decode(token));
    }

    @Test
    void jwtDecoder_shouldRetainDefaultTokenTypeValidation() {
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).type("not-a-jwt").build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims().build())).getTokenValue();

        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    private String sign(JwtClaimsSet.Builder builder) {
        return encoder.encode(JwtEncoderParameters.from(builder.build())).getTokenValue();
    }

    private JwtClaimsSet.Builder claims() {
        return JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("7")
                .id(UUID.randomUUID().toString())
                .audience(List.of("localhub-api"))
                .issuedAt(NOW.minusSeconds(60)).expiresAt(NOW.plusSeconds(900));
    }

    private byte[] randomKey(int size) {
        byte[] bytes = new byte[size];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
