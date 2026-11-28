package com.localhub.auth.integration;

import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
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

import static org.hamcrest.Matchers.aMapWithSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通过真实登录、JWT、用户Mapper和MySQL验证当前账户查询
 *
 * <p>独立临时密钥、关闭候补任务、不输出凭证，专属账户在事务结束后检查回滚
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {"localhub.waitlist.maintenance.enabled=false", "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"})
class CurrentUserIT {
    private static final String PASSWORD = "CurrentUser-Test!2026";
    private static final String JWT_SECRET = newSecret();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Autowired private AppUserMapper userMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;
    private final List<Long> fixtureIds = new ArrayList<>();
    private AppUser user;
    private AppUser other;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @BeforeEach
    void setUp() {
        user = insertUser("当前用户");
        other = insertUser("其他用户");
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void currentUser_shouldReturnOnlyJwtOwnersSafeProfileWithoutWrites(SystemRole role) throws Exception {
        jdbcTemplate.update("UPDATE app_user SET system_role = ? WHERE id = ?", role.name(), user.getId());
        String token = login(user);
        var before = snapshot();

        var result = mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("X-User-Id", other.getId()).param("userId", other.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data", aMapWithSize(5)))
                .andExpect(jsonPath("$.data.id").value(user.getId()))
                .andExpect(jsonPath("$.data.email").value(user.getEmail()))
                .andExpect(jsonPath("$.data.displayName").value("当前用户"))
                .andExpect(jsonPath("$.data.systemRole").value(role.name()))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.accessToken").doesNotExist())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false))).andReturn();
        assertFalse(result.getResponse().getContentAsString().contains(PASSWORD));
        assertEquals(before, snapshot());
    }

    @Test
    void currentUser_shouldReadChangedProfileWithoutReissuingToken() throws Exception {
        String token = login(user);
        jdbcTemplate.update("UPDATE app_user SET display_name = ?, avatar_url = ? WHERE id = ?",
                "更新后的昵称", "/avatars/new.png", user.getId());
        var before = snapshot();

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value("更新后的昵称"))
                .andExpect(jsonPath("$.data.avatarUrl").value("/avatars/new.png"))
                .andExpect(jsonPath("$.data.accessToken").doesNotExist());
        assertEquals(before, snapshot());
    }

    @Test
    void passwordChangeInvalidatesBothLoginsAndLeavesOtherAccountUsable() throws Exception {
        String phone = login(user);
        String desktop = login(user);
        String otherToken = login(other);
        String newPassword = PASSWORD + "-new";
        jdbcTemplate.update("UPDATE app_user SET password_hash = ? WHERE id = ?",
                passwordEncoder.encode(newPassword), user.getId());

        expectMe(phone, 401);
        expectMe(desktop, 401);
        expectMe(otherToken, 200);
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", user.getEmail(), "password", PASSWORD))))
                .andExpect(status().isUnauthorized());
        expectMe(login(user, newPassword), 200);
    }

    @Test
    void disableAndEnableRequiresFreshLogin() throws Exception {
        String token = login(user);
        jdbcTemplate.update("UPDATE app_user SET status = 'DISABLED' WHERE id = ?", user.getId());
        expectMe(token, 401);
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", user.getEmail(), "password", PASSWORD))))
                .andExpect(status().isForbidden());

        jdbcTemplate.update("UPDATE app_user SET status = 'ENABLED' WHERE id = ?", user.getId());
        expectMe(token, 401);
        expectMe(login(user), 200);
    }

    private void expectMe(String token, int expectedStatus) throws Exception {
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().is(expectedStatus));
    }

    @Test
    void currentUser_shouldRejectAccountDeletedAfterLogin() throws Exception {
        String token = login(other);
        assertEquals(1, userMapper.deleteById(other.getId()));
        var before = snapshot();
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        assertEquals(before, snapshot());
    }

    @Test
    void currentUser_shouldRejectMissingTokenWithoutChangingAccounts() throws Exception {
        var before = snapshot();
        mockMvc.perform(get("/api/auth/me").header("X-User-Id", user.getId()).param("userId", user.getId().toString()))
                .andExpect(status().isUnauthorized());
        assertEquals(before, snapshot());
    }

    private AppUser insertUser(String name) {
        AppUser account = new AppUser();
        account.setEmail("current-user+" + UUID.randomUUID() + "@example.com");
        account.setPasswordHash(passwordEncoder.encode(PASSWORD));
        account.setDisplayName(name);
        account.setSystemRole(SystemRole.USER);
        account.setStatus(AppUserStatus.ENABLED);
        assertEquals(1, userMapper.insert(account));
        assertNotNull(account.getId());
        fixtureIds.add(account.getId());
        return account;
    }

    private String login(AppUser account) throws Exception {
        return login(account, PASSWORD);
    }

    private String login(AppUser account, String password) throws Exception {
        var result = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", account.getEmail(), "password", password))))
                .andExpect(status().isOk()).andReturn();
        JsonNode response = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        String token = response.path("data").path("accessToken").asString();
        assertFalse(token.isBlank());
        return token;
    }

    private List<Map<String, Object>> snapshot() {
        return jdbcTemplate.queryForList("SELECT * FROM app_user WHERE id IN (?, ?) ORDER BY id", user.getId(), other.getId());
    }

    @AfterTransaction
    void verifyFixturesWereRolledBack() {
        for (Long id : fixtureIds) {
            assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app_user WHERE id = ?", Integer.class, id));
        }
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
