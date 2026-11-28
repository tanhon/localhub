package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import com.localhub.auth.service.TokenRevocationService;
import org.mockito.Mockito;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用独立测试密钥验证JWT签发器，不读取本机私有配置，也不注册HTTP认证过滤链
 */
class JwtConfigurationTest {

    @ParameterizedTest
    @ValueSource(ints = {32, 64})
    void jwtEncoder_shouldSignWithHs256AndPreserveClaims(int keyLength) {
        byte[] keyBytes = randomKey(keyLength);
        JwtEncoder encoder = encoder(keyBytes);
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        Jwt encoded = encoder.encode(JwtEncoderParameters.from(claims(now)));
        Jwt decoded = decoder(keyBytes).decode(encoded.getTokenValue());

        assertAll(
                () -> assertEquals("HS256", decoded.getHeaders().get("alg")),
                () -> assertEquals("JWT", decoded.getHeaders().get("typ")),
                () -> assertEquals("7", decoded.getSubject()),
                () -> assertEquals("localhub", decoded.getClaimAsString("iss")),
                () -> assertEquals(List.of("localhub-api"), decoded.getAudience()),
                () -> assertEquals(now, decoded.getIssuedAt()),
                () -> assertEquals(now.plusSeconds(900), decoded.getExpiresAt()),
                () -> assertFalse(decoded.hasClaim("password")),
                () -> assertFalse(decoded.hasClaim("passwordHash"))
        );
    }

    @Test
    void jwtEncoder_shouldProduceTokenThatAnotherKeyCannotVerify() {
        byte[] signingKey = randomKey(32);
        String token = encoder(signingKey)
                .encode(JwtEncoderParameters.from(claims(Instant.now())))
                .getTokenValue();

        assertDoesNotThrow(() -> decoder(signingKey).decode(token));
        assertThrows(JwtException.class, () -> decoder(randomKey(32)).decode(token));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 16, 31})
    void jwtEncoder_shouldRejectShortKeyInsteadOfUsingAnUnsafeFallback(int keyLength) {
        String encodedKey = Base64.getEncoder().encodeToString(randomKey(keyLength));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> new JwtConfiguration().jwtEncoder(encodedKey));

        assertEquals("JWT签名密钥至少需要32个字节", exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-base64!", "invalid key value"})
    void jwtEncoder_shouldRejectMalformedBase64Configuration(String encodedKey) {
        assertThrows(IllegalArgumentException.class,
                () -> new JwtConfiguration().jwtEncoder(encodedKey));
    }

    @Test
    void jwtEncoder_shouldResolvePropertyAndBeAvailableForInjection() {
        try (var context = new AnnotationConfigApplicationContext()) {
            // 测试值只存在于这个上下文，不向环境或共享配置写入密钥
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "jwt-test", Map.of("localhub.jwt.secret-base64",
                    Base64.getEncoder().encodeToString(randomKey(32)))));
            // 配置类现在同时创建验签器，需补齐其新增的应用时钟依赖
            context.registerBean(Clock.class, Clock::systemUTC);
            context.registerBean(TokenRevocationService.class,
                    () -> Mockito.mock(TokenRevocationService.class));
            context.registerBean(AppUserMapper.class, () -> Mockito.mock(AppUserMapper.class));
            context.register(JwtConfiguration.class);
            context.refresh();

            assertNotNull(context.getBean(JwtEncoder.class));
        }
    }

    private JwtEncoder encoder(byte[] keyBytes) {
        return new JwtConfiguration().jwtEncoder(Base64.getEncoder().encodeToString(keyBytes));
    }

    private NimbusJwtDecoder decoder(byte[] keyBytes) {
        // 这是测试内的验签器，尚不是业务请求使用的JwtDecoder配置
        return NimbusJwtDecoder.withSecretKey(new SecretKeySpec(keyBytes, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    private JwtClaimsSet claims(Instant now) {
        return JwtClaimsSet.builder().claim("auth_version", "0")
                .issuer("localhub")
                .subject("7")
                .audience(List.of("localhub-api"))
                .issuedAt(now)
                .expiresAt(now.plusSeconds(900))
                .build();
    }

    private byte[] randomKey(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
