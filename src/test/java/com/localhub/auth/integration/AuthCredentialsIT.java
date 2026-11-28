package com.localhub.auth.integration;

import com.localhub.auth.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通过MockMvc、真实Service、MySQL、BCrypt和JWT签发验证登录链路
 *
 * <p>请求在测试线程内执行，专属用户随测试事务回滚，两个候补任务均关闭
 * JWT使用本次测试的临时密钥，不读取或输出生产签名密钥
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"
})
class AuthCredentialsIT {
    private static final String PATH = "/api/auth/login";
    private static final String PASSWORD = "Auth-Integration!21";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecretKeySpec SIGNING_KEY = randomSigningKey();

    private final NimbusJwtDecoder jwtDecoder = NimbusJwtDecoder.withSecretKey(SIGNING_KEY)
            .macAlgorithm(MacAlgorithm.HS256).build();

    private final JdbcTemplate jdbcTemplate;
    private final MockMvc mockMvc;
    private final PasswordEncoder passwordEncoder;
    private final AuthService authService;

    private String email;
    private Long userId;
    private String passwordHash;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64",
                () -> Base64.getEncoder().encodeToString(SIGNING_KEY.getEncoded()));
    }

    private static SecretKeySpec randomSigningKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Autowired
    AuthCredentialsIT(JdbcTemplate jdbcTemplate, MockMvc mockMvc,
                      PasswordEncoder passwordEncoder, AuthService authService) {
        this.jdbcTemplate = jdbcTemplate;
        this.mockMvc = mockMvc;
        this.passwordEncoder = passwordEncoder;
        this.authService = authService;
    }

    @BeforeEach
    void setUp() {
        email = "auth-it+" + UUID.randomUUID() + "@example.com";
        passwordHash = passwordEncoder.encode(PASSWORD);
        jdbcTemplate.update("""
                INSERT INTO app_user (email, password_hash, display_name)
                VALUES (?, ?, '凭据核验测试用户')
                """, email, passwordHash);
        userId = jdbcTemplate.queryForObject(
                "SELECT id FROM app_user WHERE email = ?", Long.class, email);
    }

    @Test
    void login_shouldReturnVerifiableTokenForDatabaseUserAndRemainReadOnly() throws Exception {
        var before = userRow();

        for (int i = 0; i < 2; i++) {
            var result = mockMvc.perform(post(PATH)
                            .header("X-User-Id", 999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(requestBody(email, PASSWORD)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                    .andExpect(jsonPath("$.data", aMapWithSize(5)))
                    .andExpect(jsonPath("$.data.accessToken").isString())
                    .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                    .andExpect(jsonPath("$.data.userId").value(userId))
                    .andExpect(jsonPath("$.data.displayName").value("凭据核验测试用户"))
                    .andExpect(content().string(not(containsString(passwordHash))))
                    .andExpect(content().string(not(containsString(PASSWORD))))
                    .andReturn();

            var data = JSON.readTree(result.getResponse()
                    .getContentAsString(StandardCharsets.UTF_8)).path("data");
            // 验证HTTP实际返回的令牌能验签，身份来自数据库而不是伪造的X-User-Id
            Jwt jwt = jwtDecoder.decode(data.path("accessToken").asString());
            assertEquals(userId.toString(), jwt.getSubject());
            assertEquals(jwt.getExpiresAt(), Instant.parse(data.path("expiresAt").asString()));
            assertNull(result.getRequest().getSession(false));
        }

        assertEquals(before, userRow());
    }

    @Test
    void verifyCredentials_shouldUseSameUnauthorizedResponseForWrongPasswordAndMissingUser() throws Exception {
        var before = userRow();
        String wrongPasswordBody = verifyRequest(email, "Wrong-Password!21")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("邮箱或密码错误"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String missingUserBody = verifyRequest("missing-" + UUID.randomUUID() + "@example.com", PASSWORD)
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertEquals(wrongPasswordBody, missingUserBody);
        assertEquals(before, userRow());
    }

    @Test
    void verifyCredentials_shouldCheckDisabledStatusOnlyAfterPasswordMatches() throws Exception {
        jdbcTemplate.update("UPDATE app_user SET status = 'DISABLED' WHERE id = ?", userId);
        var before = userRow();

        verifyRequest(email, PASSWORD)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        verifyRequest(email, "Wrong-Password!21")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("邮箱或密码错误"));

        assertEquals(before, userRow());
    }

    @Test
    void verifyCredentials_shouldAccept72Utf8BytesButRejectMore() throws Exception {
        String boundaryPassword = "中".repeat(24);
        updatePassword(boundaryPassword);
        var before = userRow();

        verifyRequest(email, boundaryPassword).andExpect(status().isOk());
        verifyRequest(email, "中".repeat(25))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").isEmpty());

        assertEquals(before, userRow());
    }

    @Test
    void verifyCredentials_shouldNotTrimTheSubmittedPassword() throws Exception {
        String passwordWithSpaces = "  Keep-My-Spaces!21  ";
        updatePassword(passwordWithSpaces);

        verifyRequest(email, passwordWithSpaces).andExpect(status().isOk());
        verifyRequest(email, passwordWithSpaces.trim()).andExpect(status().isUnauthorized());
    }

    @Test
    void verifyCredentials_shouldNormalizeEmailForDirectServiceCalls() {
        assertEquals(userId, authService.verifyCredentials("  " + email + "  ", PASSWORD).getId());
    }

    @Test
    void verifyCredentials_shouldRejectDemoPlaceholderInsteadOfTreatingItAsARealPassword() throws Exception {
        jdbcTemplate.update("UPDATE app_user SET password_hash = ? WHERE id = ?",
                "DEMO_ONLY_NOT_A_LOGIN_PASSWORD", userId);

        verifyRequest(email, PASSWORD)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("邮箱或密码错误"));
    }

    @Test
    void login_shouldNotCreateHttpSessionOrAuthenticateLaterRequestsWithoutToken() throws Exception {
        verifyRequest(email, PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isString())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        // 领取JWT不等于建立Session，后续请求不携带身份仍应被拒绝
        mockMvc.perform(get("/api/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    private ResultActions verifyRequest(String requestEmail, String password) throws Exception {
        return mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                .content(requestBody(requestEmail, password)));
    }

    private String requestBody(String requestEmail, String password) {
        return JSON.writeValueAsString(Map.of("email", requestEmail, "password", password));
    }

    private void updatePassword(String rawPassword) {
        jdbcTemplate.update("UPDATE app_user SET password_hash = ? WHERE id = ?",
                passwordEncoder.encode(rawPassword), userId);
    }

    private Map<String, Object> userRow() {
        return jdbcTemplate.queryForMap("SELECT * FROM app_user WHERE id = ?", userId);
    }

    @AfterTransaction
    void verifyTemporaryUserWasRolledBack() {
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM app_user WHERE email = ?", Integer.class, email));
    }
}
