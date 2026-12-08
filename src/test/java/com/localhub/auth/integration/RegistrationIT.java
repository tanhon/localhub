package com.localhub.auth.integration;

import java.util.Locale;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 用真实MySQL、BCrypt和JWT验证注册闭环，只操作随机邮箱对应的专属账号
 *
 * <p>普通用例回滚并核查清理；并发用例明确关闭测试事务，在finally中清理自身账号
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {"localhub.waitlist.maintenance.enabled=false", "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"})
class RegistrationIT {
    private static final String PASSWORD = "Example-Password2026!";
    private static final String SECRET = newSecret();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordEncoder encoder;
    @Autowired private JwtDecoder decoder;
    private final List<String> fixtureEmails = new ArrayList<>();

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> SECRET);
    }

    @BeforeEach
    void requireActualDatabaseNicknameConstraint() {
        var columns = jdbc.queryForList("""
                SELECT COLUMN_NAME, NON_UNIQUE, SUB_PART
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_user'
                  AND INDEX_NAME = 'uk_app_user_display_name'
                """);
        assertEquals(1, columns.size(), "实际数据库必须先添加完整昵称唯一索引，不能只修改schema.sql");
        assertEquals("display_name", columns.getFirst().get("COLUMN_NAME"));
        assertEquals(0, ((Number) columns.getFirst().get("NON_UNIQUE")).intValue());
        assertNull(columns.getFirst().get("SUB_PART"));
    }

    @Test
    void register_shouldCreateUserThenAllowRealLoginButNotAdministratorAccess() throws Exception {
        String email = newEmail();
        var body = Map.<String, Object>of("email", " " + email + " ", "password", PASSWORD,
                "confirmPassword", PASSWORD, "systemRole", "ADMIN", "status", "DISABLED",
                "displayName", "不能采用的客户端昵称", "id", 999999L);
        var result = mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(body)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.data", aMapWithSize(5)))
                .andExpect(jsonPath("$.data.email").value(email))
                .andExpect(jsonPath("$.data.systemRole").value("USER"))
                .andExpect(jsonPath("$.data.accessToken").doesNotExist())
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.confirmPassword").doesNotExist())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false))).andReturn();
        JsonNode profile = json(result).path("data");
        var row = account(email);
        assertEquals(profile.path("id").asLong(), ((Number) row.get("id")).longValue());
        assertEquals("USER", row.get("system_role"));
        assertEquals("ENABLED", row.get("status"));
        assertTrue(row.get("display_name").toString().matches("user_[a-f0-9]{32}"));
        assertNull(row.get("avatar_url"));
        String hash = row.get("password_hash").toString();
        assertTrue(encoder.matches(PASSWORD, hash), "数据库应保存可核验的BCrypt哈希");
        assertNotEquals(PASSWORD, hash);
        assertNotNull(row.get("created_at"));
        assertNotNull(row.get("updated_at"));
        assertFalse(result.getResponse().getContentAsString().contains(PASSWORD));

        mockMvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        String token = login(email);
        var jwt = decoder.decode(token);
        assertEquals(Long.toString(profile.path("id").asLong()), jwt.getSubject());
        assertEquals(List.of("USER"), jwt.getClaimAsStringList("roles"));
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.email").value(email));
        mockMvc.perform(post("/api/admin/activities").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        assertTrue(row.equals(account(email)), "登录和读取不能修改注册资料");
    }

    @Test
    void register_shouldTranslateRealDuplicateEmailAndPreserveOriginalRow() throws Exception {
        String email = newEmail();
        register(email, PASSWORD, PASSWORD, 200);
        var before = account(email);
        var duplicate = register(email.toUpperCase(Locale.ROOT), PASSWORD, PASSWORD, 409);
        assertEquals("该邮箱已注册", json(duplicate).path("message").asString());
        assertEquals(1, count(email));
        assertTrue(before.equals(account(email)), "重复注册不能覆盖密码、昵称或权限");
    }

    @Test
    void register_shouldKeepDifferentUsersNicknamesUnique() throws Exception {
        String first = newEmail();
        String second = newEmail();
        register(first, PASSWORD, PASSWORD, 200);
        register(second, PASSWORD, PASSWORD, 200);
        assertNotEquals(account(first).get("display_name"), account(second).get("display_name"));
        assertThrows(DuplicateKeyException.class,
                () -> jdbc.update("UPDATE app_user SET display_name = ? WHERE email = ?",
                        account(first).get("display_name"), second));
    }

    @Test
    void register_shouldRecoverFromRealNicknameCollision() throws Exception {
        UUID occupied = UUID.randomUUID();
        UUID replacement = UUID.randomUUID();
        String owner = insertNicknameOwner(occupied);
        String email = newEmail();
        var before = account(owner);
        try (MockedStatic<UUID> ids = mockStatic(UUID.class)) {
            ids.when(UUID::randomUUID).thenReturn(occupied, replacement);
            register(email, PASSWORD, PASSWORD, 200);
        }
        assertEquals(nickname(replacement), account(email).get("display_name"));
        assertTrue(before.equals(account(owner)), "碰撞不能改动昵称原拥有者");
    }

    @Test
    void register_shouldStopRepeatedRealNicknameCollisionsWithoutCreatingAccount() throws Exception {
        UUID occupied = UUID.randomUUID();
        String owner = insertNicknameOwner(occupied);
        String email = newEmail();
        var before = account(owner);
        try (MockedStatic<UUID> ids = mockStatic(UUID.class)) {
            ids.when(UUID::randomUUID).thenReturn(occupied);
            register(email, PASSWORD, PASSWORD, 500);
        }
        assertEquals(0, count(email));
        assertTrue(before.equals(account(owner)), "重试耗尽不能覆盖已有账号");
    }

    @ParameterizedTest
    @MethodSource("invalidPasswords")
    void register_shouldNotCreateAccountForInvalidPassword(String password, String message) throws Exception {
        String email = newEmail();
        var result = register(email, password, password, 400);
        assertEquals(message, json(result).path("message").asString());
        assertEquals(0, count(email));
    }

    static Stream<Arguments> invalidPasswords() {
        return Stream.of(
                Arguments.of("short", "密码长度不能少于8个字符"),
                Arguments.of("a".repeat(7), "密码长度不能少于8个字符"),
                Arguments.of("abcdef12", "密码需包含大小写字母和数字"),
                Arguments.of("ABCDEF12", "密码需包含大小写字母和数字"),
                Arguments.of("Abcdefgh", "密码需包含大小写字母和数字"),
                Arguments.of("a".repeat(73), "密码超出长度限制"),
                Arguments.of("Example Password2026!", "密码不能含有非法字符"),
                Arguments.of("Example/Password2026!", "密码不能含有非法字符"),
                Arguments.of("Example中文Password2026!", "密码不能含有非法字符")
        );
    }

    @Test
    void register_shouldRejectDifferentConfirmationWithoutCreatingAccount() throws Exception {
        String email = newEmail();
        register(email, PASSWORD, "Different-Password2026!", 400);
        assertEquals(0, count(email));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void register_shouldCreateExactlyOneAccountForTwoConcurrentRequests() throws Exception {
        // 工作线程不会继承测试事务，因此本用例显式提交并只清理自己的随机邮箱
        String email = newEmail();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            Callable<Integer> request = () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试开始信号超时");
                return mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                                .content(JSON.writeValueAsString(Map.of("email", email, "password", PASSWORD, "confirmPassword", PASSWORD))))
                        .andReturn().getResponse().getStatus();
            };
            var first = pool.submit(request);
            var second = pool.submit(request);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var statuses = new ArrayList<>(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)));
            statuses.sort(Integer::compareTo);
            assertEquals(List.of(200, 409), statuses);
            assertEquals(1, count(email));
            assertEquals("USER", account(email).get("system_role"));
        } finally {
            start.countDown();
            pool.shutdownNow();
            boolean terminated = pool.awaitTermination(20, TimeUnit.SECONDS);
            jdbc.update("DELETE FROM app_user WHERE email = ?", email);
            assertEquals(0, count(email), "并发用例专属账号必须清理");
            assertTrue(terminated, "并发请求线程必须结束");
        }
    }

    private MvcResult register(String email, String password, String confirmation, int expectedStatus) throws Exception {
        return mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", email, "password", password, "confirmPassword", confirmation))))
                .andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").value(expectedStatus)).andReturn();
    }

    private String login(String email) throws Exception {
        var result = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn();
        String token = json(result).path("data").path("accessToken").asString();
        assertFalse(token.isBlank());
        return token;
    }

    private String insertNicknameOwner(UUID id) {
        String email = newEmail();
        jdbc.update("INSERT INTO app_user (email, password_hash, display_name) VALUES (?, ?, ?)",
                email, encoder.encode(PASSWORD), nickname(id));
        return email;
    }

    private String nickname(UUID id) {
        return "user_" + id.toString().replace("-", "");
    }

    private String newEmail() {
        String email = "registration+" + UUID.randomUUID() + "@example.com";
        fixtureEmails.add(email);
        return email;
    }

    private Map<String, Object> account(String email) {
        return jdbc.queryForMap("SELECT * FROM app_user WHERE email = ?", email);
    }

    private int count(String email) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE email = ?", Integer.class, email);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @AfterTransaction
    void verifyFixtureRollback() {
        for (String email : fixtureEmails) assertEquals(0, count(email), "事务结束后专属账号必须不存在");
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
