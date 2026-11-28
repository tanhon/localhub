package com.localhub.auth.integration;

import com.localhub.auth.config.JwtConfiguration;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.auth.service.impl.TokenRevocationServiceImpl;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实 MySQL、JWT 认证和 Redis Cluster 验证退出登录。
 *
 * <p>每个用例清理自己写入的 Redis 键和 MySQL 账户。
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {"localhub.waitlist.maintenance.enabled=false", "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"})
class LogoutIT {
    private static final String PASSWORD = "Logout-Test!2026";
    private static final String JWT_SECRET = newSecret();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String READY_KEY = "localhub:auth:{auth-revocation}:ready";
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AppUserMapper users;
    @Autowired private PasswordEncoder passwords;
    @Autowired private JwtDecoder decoder;
    @Autowired private JwtEncoder encoder;
    @Autowired private JwtTokenIssuer issuer;
    @Autowired private StringRedisTemplate redis;
    @Autowired private TokenRevocationService revocations;
    @Autowired private Clock clock;
    private final List<Long> userIds = new ArrayList<>();
    private final List<String> tokenIds = new ArrayList<>();

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @Test
    void readinessAndRevocations_shouldShareOneClusterSlot() {
        try (var cluster = Objects.requireNonNull(redis.getConnectionFactory()).getClusterConnection()) {
            byte[] readiness = READY_KEY.getBytes(StandardCharsets.UTF_8);
            byte[] revoked = tokenKey(UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8);
            assertEquals(cluster.clusterGetSlotForKey(readiness), cluster.clusterGetSlotForKey(revoked));
        }
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void logout_shouldRevokeOnlyCurrentTokenAndKeepOtherLoginsUsable(SystemRole role) throws Exception {
        AppUser owner = insertUser(role);
        AppUser other = insertUser(SystemRole.USER);
        Jwt first = login(owner);
        Jwt second = login(owner);
        Jwt otherToken = login(other);
        assertNotEquals(first.getId(), second.getId());
        var accountBefore = jdbc.queryForMap("SELECT * FROM app_user WHERE id = ?", owner.getId());

        currentUser(first, 200);
        Instant beforeLogout = clock.instant();
        mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, bearer(first))
                        .header("X-User-Id", other.getId()).param("userId", other.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));
        assertEquals("1", redis.opsForValue().get(tokenKey(first.getId())));
        long ttl = remainingMillis(first.getId());
        Instant keepUntil = first.getExpiresAt().plusSeconds(60);
        assertTrue(ttl <= Duration.between(beforeLogout, keepUntil).toMillis() + 100);
        assertTrue(ttl >= Duration.between(clock.instant(), keepUntil).toMillis() - 100);
        assertFalse(hasRevocation(second.getId()));
        assertFalse(hasRevocation(otherToken.getId()));
        currentUser(first, 401);
        // 同一已撤销令牌也不能通过管理端的角色规则
        mockMvc.perform(get("/api/admin/activities").header(HttpHeaders.AUTHORIZATION, bearer(first)))
                .andExpect(status().isUnauthorized());
        currentUser(second, 200);
        currentUser(otherToken, 200);
        assertEquals(accountBefore, jdbc.queryForMap("SELECT * FROM app_user WHERE id = ?", owner.getId()));

        mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, bearer(first)))
                .andExpect(status().isUnauthorized());
        assertTrue(remainingMillis(first.getId()) <= ttl);
    }

    @Test
    void repeatedStorage_shouldKeepFirstExpiryAndBeReadableByNewServiceInstance() throws Exception {
        Jwt token = login(insertUser(SystemRole.USER));
        Instant firstTime = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        var firstService = new TokenRevocationServiceImpl(redis, Clock.fixed(firstTime, ZoneOffset.UTC));
        firstService.revoke(token.getId(), Long.valueOf(token.getSubject()), token.getExpiresAt());
        long firstDeadline = clock.millis() + remainingMillis(token.getId());

        // 模拟稍后的重试与组件重新创建，不声称这等于进程重启测试
        var anotherService = new TokenRevocationServiceImpl(
                redis,
                Clock.fixed(firstTime.plusSeconds(10), ZoneId.of("Asia/Shanghai"))
        );
        anotherService.revoke(token.getId(), Long.valueOf(token.getSubject()), token.getExpiresAt());
        assertTrue(anotherService.isRevoked(token.getId()));
        long deadlineAfterRetry = clock.millis() + remainingMillis(token.getId());
        assertTrue(Math.abs(firstDeadline - deadlineAfterRetry) < 2_000);
        currentUser(token, 401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-id", "invalid-id", "expired", "old-signature"})
    void rejectedToken_shouldNeverCreateRevocationRecord(String scenario) throws Exception {
        AppUser user = insertUser(SystemRole.USER);
        String id = (scenario.equals("invalid-id") ? "invalid-" : "") + UUID.randomUUID();
        tokenIds.add(id);
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").audience(List.of("localhub-api"))
                .subject(user.getId().toString()).id(id).issuedAt(now.minusSeconds(60))
                .expiresAt(now.plusSeconds(900)).claim("roles", List.of("USER"));
        if (scenario.equals("missing-id")) claims.claims(map -> map.remove("jti"));
        if (scenario.equals("expired")) claims.expiresAt(now.minusSeconds(1));
        JwtEncoder signer = scenario.equals("old-signature")
                ? new JwtConfiguration().jwtEncoder(newSecret())
                : encoder;
        String token = signer.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
        mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        assertFalse(hasRevocation(id));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentLogoutRequests_shouldNeverProduceDuplicateRecordsOr500() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AppUser user = insertUser(SystemRole.USER);
            Jwt first = login(user);
            Jwt second = login(user);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> requests = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                requests.add(pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("启动信号超时");
                    return mockMvc.perform(post("/api/auth/logout")
                                    .header(HttpHeaders.AUTHORIZATION, bearer(first)))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            int firstStatus = requests.get(0).get(20, TimeUnit.SECONDS);
            int secondStatus = requests.get(1).get(20, TimeUnit.SECONDS);
            // 两次均先通过认证时都可成功；后到的请求也可能先读到撤销记录而返回401
            assertTrue(firstStatus == 200 || firstStatus == 401);
            assertTrue(secondStatus == 200 || secondStatus == 401);
            assertTrue(firstStatus == 200 || secondStatus == 200);
            assertEquals("1", redis.opsForValue().get(tokenKey(first.getId())));
            currentUser(first, 401);
            currentUser(second, 200);
        } finally {
            stopWorkersAndCleanFixtures(pool);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentStorage_shouldLeaveOneRevocationMarkerWithExpiry() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AppUser user = insertUser(SystemRole.USER);
            Jwt token = login(user);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                writes.add(pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("启动信号超时");
                    revocations.revoke(token.getId(), user.getId(), token.getExpiresAt());
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> write : writes) write.get(20, TimeUnit.SECONDS);
            assertEquals("1", redis.opsForValue().get(tokenKey(token.getId())));
            assertTrue(remainingMillis(token.getId()) > 0);
            assertTrue(revocations.isRevoked(token.getId()));
        } finally {
            stopWorkersAndCleanFixtures(pool);
        }
    }

    @Test
    void redis_shouldExpireRevocationAfterItsRetentionWindow() throws InterruptedException {
        String id = UUID.randomUUID().toString();
        tokenIds.add(id);
        // 模拟已进入退出流程的令牌，保留余量只剩 3 秒。
        revocations.revoke(id, 7L, clock.instant().minusSeconds(57));
        assertTrue(revocations.isRevoked(id));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (hasRevocation(id) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(revocations.isRevoked(id));
    }

    @Test
    @EnabledIfSystemProperty(named = "localhub.test.redis.isolated", matches = "true")
    void uninitializedRedis_shouldReturn503ForAuthenticationAndLogout() throws Exception {
        Jwt token = login(insertUser(SystemRole.USER));
        assertEquals("1", redis.opsForValue().get(READY_KEY));
        try {
            assertTrue(Boolean.TRUE.equals(redis.delete(READY_KEY)));
            currentUser(token, 503);
            mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value(503));
            assertFalse(hasRevocation(token.getId()));
        } finally {
            redis.opsForValue().set(READY_KEY, "1");
        }
        currentUser(token, 200);
    }

    @Test
    @EnabledIfSystemProperty(named = "localhub.test.redis.unavailable", matches = "true")
    void unavailableCluster_shouldReturn503ForAuthenticationAndLogout() throws Exception {
        Jwt token = issuer.issueAccessToken(1L, SystemRole.USER, 0L);
        currentUser(token, 503);
        mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503));
    }

    private AppUser insertUser(SystemRole role) {
        AppUser user = new AppUser();
        user.setEmail("logout-it+" + UUID.randomUUID() + "@example.com");
        user.setDisplayName("logout_" + UUID.randomUUID().toString().replace("-", ""));
        user.setPasswordHash(passwords.encode(PASSWORD));
        user.setSystemRole(role);
        user.setStatus(AppUserStatus.ENABLED);
        assertEquals(1, users.insert(user));
        userIds.add(user.getId());
        return user;
    }

    private Jwt login(AppUser user) throws Exception {
        var result = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", user.getEmail(), "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn();
        String token = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("accessToken").asString();
        assertFalse(token.isBlank());
        Jwt jwt = decoder.decode(token);
        tokenIds.add(jwt.getId());
        return jwt;
    }

    private void currentUser(Jwt token, int expectedStatus) throws Exception {
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().is(expectedStatus));
    }

    private String bearer(Jwt token) {
        return "Bearer " + token.getTokenValue();
    }

    private static String tokenKey(String id) {
        return "localhub:auth:{auth-revocation}:revoked:" + id;
    }

    private boolean hasRevocation(String id) {
        return Boolean.TRUE.equals(redis.hasKey(tokenKey(id)));
    }

    private long remainingMillis(String id) {
        Long ttl = redis.getExpire(tokenKey(id), TimeUnit.MILLISECONDS);
        assertNotNull(ttl);
        assertTrue(ttl > 0, "撤销键必须存在且带有过期时间");
        return ttl;
    }

    private void stopWorkersAndCleanFixtures(ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        // 主线程的测试事务不会传入工作线程，因此必须等待结束后显式清理
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "测试线程未结束，停止清理以免与写入竞争");
        for (Long id : userIds) jdbc.update("DELETE FROM app_user WHERE id = ?", id);
        cleanRedisAndVerifyFixturesGone();
    }

    @AfterTransaction
    void cleanRedisAndVerifyFixturesGone() {
        for (String id : tokenIds) {
            redis.delete(tokenKey(id));
            assertFalse(hasRevocation(id));
        }
        for (Long id : userIds) assertEquals(0,
                jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id = ?", Integer.class, id));
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
