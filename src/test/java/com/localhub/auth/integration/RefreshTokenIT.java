package com.localhub.auth.integration;

import com.localhub.auth.config.RefreshTokenCookieSupport;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通过真实 MySQL、触发器、事务提交和 MockMvc 验证 Refresh Token 登录、轮换、复用整链撤销与登出。
 */
@Tag("integration")
@ActiveProfiles("local")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"
})
class RefreshTokenIT {

    private static final String ORIGIN = "http://127.0.0.1:8080";
    private static final String PASSWORD = "Refresh-Integration!21";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecretKeySpec SIGNING_KEY = randomSigningKey();

    private final NimbusJwtDecoder jwtDecoder = NimbusJwtDecoder.withSecretKey(SIGNING_KEY)
            .macAlgorithm(MacAlgorithm.HS256).build();

    private final JdbcTemplate jdbcTemplate;
    private final MockMvc mockMvc;
    private final PasswordEncoder passwordEncoder;

    private String email;
    private Long userId;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64",
                () -> Base64.getEncoder().encodeToString(SIGNING_KEY.getEncoded()));
    }

    @Autowired
    RefreshTokenIT(JdbcTemplate jdbcTemplate, MockMvc mockMvc, PasswordEncoder passwordEncoder) {
        this.jdbcTemplate = jdbcTemplate;
        this.mockMvc = mockMvc;
        this.passwordEncoder = passwordEncoder;
    }

    @BeforeEach
    void setUp() {
        email = "refresh-it+" + UUID.randomUUID() + "@example.com";
        jdbcTemplate.update("""
                INSERT INTO app_user (email, password_hash, display_name)
                VALUES (?, ?, '刷新令牌集成用户')
                """, email, passwordEncoder.encode(PASSWORD));
        userId = jdbcTemplate.queryForObject(
                "SELECT id FROM app_user WHERE email = ?", Long.class, email);
    }

    @AfterEach
    void tearDown() {
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM auth_refresh_family WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", userId);
        }
    }

    @Test
    void browserLoginRefreshRotateAndReuseDetection_shouldCommitRevocationInMySQL() throws Exception {
        // 1. 浏览器登录签发 R1，MySQL 仅存 SHA-256 哈希
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Strict")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/api/auth/refresh")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, not(containsString("Secure"))))
                .andReturn();

        String r1 = extractCookieValue(loginResult);
        assertNotNull(r1);
        byte[] r1Hash = sha256(r1);
        byte[] storedHash = jdbcTemplate.queryForObject(
                "SELECT current_token_hash FROM auth_refresh_family WHERE user_id = ?",
                byte[].class, userId);
        assertArrayEquals(r1Hash, storedHash);

        // 2. 用 R1 刷新（即使携带已过期/损坏的 Bearer 也能跳过过滤链），轮换得到 R2 与新 Access Token
        MvcResult refresh1 = mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer expired-or-malformed")
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(userId))
                .andReturn();

        String r2 = extractCookieValue(refresh1);
        assertNotNull(r2);
        assertNotEquals(r1, r2);
        String refreshedAccessToken = JSON.readTree(refresh1.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("accessToken").asString();
        Jwt jwt = jwtDecoder.decode(refreshedAccessToken);
        assertEquals(userId.toString(), jwt.getSubject());

        // 3. 故意复用已被轮换掉的 R1 -> 返回 401 清 Cookie，并真正提交整条家族撤销
        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));

        Object revokedAt = jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM auth_refresh_family WHERE user_id = ?",
                Object.class, userId);
        assertNotNull(revokedAt, "复用检测必须提交家族 revoked_at");

        // 4. 原先最新的 R2 也随整条家族一起失效
        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r2)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
    }

    @Test
    void authVersionBumpAndReEnable_shouldKeepOldRefreshFamilyInvalid() throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody()))
                .andExpect(status().isOk())
                .andReturn();
        String r1 = extractCookieValue(loginResult);

        // 禁用再重新启用，触发器会两次自增 auth_version
        jdbcTemplate.update("UPDATE app_user SET status = 'DISABLED' WHERE id = ?", userId);
        jdbcTemplate.update("UPDATE app_user SET status = 'ENABLED' WHERE id = ?", userId);

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
    }

    @Test
    void expiredFamily_shouldBeRejectedAndCleared() throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody()))
                .andExpect(status().isOk())
                .andReturn();
        String r1 = extractCookieValue(loginResult);

        jdbcTemplate.update(
                "UPDATE auth_refresh_family SET expires_at = '2020-01-01 00:00:00.000' WHERE user_id = ?",
                userId);

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
    }

    @Test
    void cookieLogout_shouldRevokeFamilyIdempotentlyAndAllowNonOriginLoginWithoutFamily() throws Exception {
        // 无 Origin 登录不创建 refresh family，也不写 Cookie
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody()))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM auth_refresh_family WHERE user_id = ?", Integer.class, userId));

        // 浏览器登录创建 family
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody()))
                .andExpect(status().isOk())
                .andReturn();
        String r1 = extractCookieValue(loginResult);

        // Cookie 登出（带过期 Bearer 同样放行），幂等返回 200 并清 Cookie
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/auth/refresh/logout")
                            .header(HttpHeaders.ORIGIN, ORIGIN)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer expired-token")
                            .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
        }

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, r1)))
                .andExpect(status().isUnauthorized());
    }

    private String loginBody() {
        return JSON.writeValueAsString(Map.of("email", email, "password", PASSWORD));
    }

    private static String extractCookieValue(MvcResult result) {
        String header = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        if (header == null) {
            return null;
        }
        String prefix = RefreshTokenCookieSupport.COOKIE_NAME + "=";
        int start = header.indexOf(prefix);
        if (start < 0) {
            return null;
        }
        int end = header.indexOf(';', start + prefix.length());
        return end < 0 ? header.substring(start + prefix.length()) : header.substring(start + prefix.length(), end);
    }

    private static byte[] sha256(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static SecretKeySpec randomSigningKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return new SecretKeySpec(bytes, "HmacSHA256");
    }
}
