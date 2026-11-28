package com.localhub.notification.integration;

import com.localhub.user.domain.SystemRole;

import com.localhub.auth.jwt.JwtTokenIssuer;

import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.notification.service.NotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.security.SecureRandom;
import java.util.Base64;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实MySQL验证通知计数、归属、首次已读时间和重复请求
 *
 * <p>不为测试添加外层事务，并发线程分别经过真实Service代理，测试数据按自建用户清理
 */
@Tag("integration")
@ActiveProfiles("local")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false"
        }
)
class NotificationReadIT {
    private static final String JWT_SECRET = newSecret();
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 10, 24, 12, 0);

    private final JdbcTemplate jdbcTemplate;
    private final NotificationMapper notificationMapper;
    private final NotificationService notificationService;
    private final MockMvc mockMvc;
    private final JwtTokenIssuer jwtTokenIssuer;

    private Long userId;
    private Long otherUserId;
    private long unreadId;
    private long anotherUnreadId;
    private long readId;
    private long foreignId;

    @Autowired
    NotificationReadIT(JdbcTemplate jdbcTemplate, NotificationMapper notificationMapper,
                       NotificationService notificationService, MockMvc mockMvc, JwtTokenIssuer jwtTokenIssuer) {
        this.jdbcTemplate = jdbcTemplate;
        this.notificationMapper = notificationMapper;
        this.notificationService = notificationService;
        this.mockMvc = mockMvc;
        this.jwtTokenIssuer = jwtTokenIssuer;
    }

    @BeforeEach
    void setUp() {
        String token = UUID.randomUUID().toString();
        userId = insertUser("notice-read-" + token + "@example.com");
        otherUserId = insertUser("notice-read-other-" + token + "@example.com");
        unreadId = insertNotification(userId, 0);
        anotherUnreadId = insertNotification(userId, 0);
        readId = insertNotification(userId, 1);
        foreignId = insertNotification(otherUserId, 0);
    }

    @Test
    @DisplayName("未读计数只计算本人未读记录，查询不修改任何通知")
    void countUnread_shouldIsolateUserAndRemainReadOnly() throws Exception {
        var before = snapshot();

        assertEquals(2, notificationService.countUnread(userId));
        assertEquals(1, notificationService.countUnread(otherUserId));
        mockMvc.perform(get("/api/notifications/unread-count").header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId)
                        .param("userId", String.valueOf(otherUserId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(2));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("标记本人通知后未读数量从2变为1，只更新已读状态和对应时间")
    void markRead_shouldPersistStateAndRefreshCountAndList() throws Exception {
        var before = snapshot();
        var original = notificationRow(unreadId);

        mockMvc.perform(post("/api/notifications/{notificationId}/read", unreadId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        var updated = notificationRow(unreadId);
        assertEquals(1, ((Number) updated.get("is_read")).intValue());
        assertNotNull(updated.get("read_at"));
        assertEquals(updated.get("read_at"), updated.get("updated_at"));
        for (String column : List.of("id", "user_id", "type", "title", "content",
                "biz_type", "biz_id", "dedup_key", "created_at")) {
            assertEquals(original.get(column), updated.get(column), column + "不应改变");
        }
        assertEquals(before.stream().filter(row -> !isNotification(row, unreadId)).toList(),
                snapshot().stream().filter(row -> !isNotification(row, unreadId)).toList());
        assertEquals(1, notificationService.countUnread(userId));
        var remaining = notificationService.listNotifications(userId, new NotificationQuery(0, 1, 10));
        assertEquals(List.of(anotherUnreadId), remaining.records().stream().map(item -> item.id()).toList());
        mockMvc.perform(get("/api/notifications/unread-count").header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(1));
    }

    @Test
    @DisplayName("重复读取已读通知仍成功，保留首次已读时间和更新时间")
    void markRead_shouldKeepOriginalTimestampsOnRepeatedRequest() throws Exception {
        // 预置已读记录使用明确的历史时间，不依赖sleep等待时钟推进
        var before = snapshot();

        for (int request = 0; request < 2; request++) {
            mockMvc.perform(post("/api/notifications/{notificationId}/read", readId)
                            .header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                    .andExpect(status().isOk());
        }

        assertEquals(before, snapshot());
        assertEquals(CREATED_AT.plusMinutes(1), notificationMapper.selectOwnedById(userId, readId).getReadAt());
    }

    @Test
    @DisplayName("操作其他用户的通知返回404，不改变双方的数据")
    void markRead_shouldHideForeignNotification() throws Exception {
        var before = snapshot();

        mockMvc.perform(post("/api/notifications/{notificationId}/read", foreignId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        assertNull(notificationMapper.selectOwnedById(userId, foreignId));
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("操作已不存在的通知同样返回404，不泄露记录归属")
    void markRead_shouldReturnNotFoundForMissingNotification() throws Exception {
        jdbcTemplate.update("DELETE FROM notification WHERE id = ? AND user_id = ?", unreadId, userId);
        var before = snapshot();

        mockMvc.perform(post("/api/notifications/{notificationId}/read", unreadId)
                        .header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("缺少Bearer令牌时计数和标记均返回401且不修改数据")
    void notificationReadEndpoints_shouldRequireIdentity() throws Exception {
        var before = snapshot();

        mockMvc.perform(get("/api/notifications/unread-count"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/notifications/{notificationId}/read", unreadId))
                .andExpect(status().isUnauthorized());

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("真实条件更新第一次影响1行，第二次影响0行且不重写时间")
    void conditionalUpdate_shouldApplyOnlyOnceAndMapReadAtCorrectly() {
        var firstReadTime = CREATED_AT.plusHours(1);

        assertEquals(1, notificationMapper.markOwnedUnreadAsRead(userId, unreadId, firstReadTime));
        var afterFirst = snapshot();
        assertEquals(0, notificationMapper.markOwnedUnreadAsRead(userId, unreadId, firstReadTime.plusHours(1)));

        var owned = notificationMapper.selectOwnedById(userId, unreadId);
        assertEquals(unreadId, owned.getId());
        assertEquals(1, owned.getIsRead());
        assertEquals(firstReadTime, owned.getReadAt());
        assertEquals(afterFirst, snapshot());
    }

    @Test
    @DisplayName("8个并发已读请求均正常返回，最终只有目标通知变为已读")
    void markRead_shouldHandleConcurrentRequestsIdempotently() throws Exception {
        int requestCount = 8;
        var pool = Executors.newFixedThreadPool(requestCount);
        var ready = new CountDownLatch(requestCount);
        var start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        var before = snapshot();

        try {
            for (int request = 0; request < requestCount; request++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("并发测试未收到开始信号");
                    }
                    notificationService.markRead(userId, unreadId);
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "并发请求应全部就绪");
            start.countDown();
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "清理数据前必须结束测试线程");
        }

        assertEquals(1, notificationService.countUnread(userId));
        var updated = notificationRow(unreadId);
        assertEquals(1, ((Number) updated.get("is_read")).intValue());
        assertNotNull(updated.get("read_at"));
        assertEquals(updated.get("read_at"), updated.get("updated_at"));
        assertEquals(before.stream().filter(row -> !isNotification(row, unreadId)).toList(),
                snapshot().stream().filter(row -> !isNotification(row, unreadId)).toList());
        var afterConcurrentRead = snapshot();
        notificationService.markRead(userId, unreadId);
        assertEquals(afterConcurrentRead, snapshot());
    }

    @Test
    @DisplayName("本人的未读消息全部读完后返回0，不受其他用户未读记录影响")
    void countUnread_shouldReturnZeroAfterAllOwnedNotificationsRead() throws Exception {
        notificationService.markRead(userId, unreadId);
        notificationService.markRead(userId, anotherUnreadId);

        assertEquals(0, notificationService.countUnread(userId));
        assertEquals(1, notificationService.countUnread(otherUserId));
        mockMvc.perform(get("/api/notifications/unread-count").header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(0));
    }

    @AfterEach
    void tearDown() {
        // 只移除本测试新建用户的通知和用户，不触及已有业务记录
        for (Long ownerId : new Long[]{userId, otherUserId}) {
            if (ownerId != null) {
                jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", ownerId);
                jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", ownerId);
            }
        }
    }

    private long insertUser(String email) {
        return insertAndReturnId("""
                INSERT INTO app_user (email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', '通知已读测试用户', 'USER', 'ENABLED')
                """, email);
    }

    private long insertNotification(Long ownerId, int isRead) {
        LocalDateTime readAt = isRead == 1 ? CREATED_AT.plusMinutes(1) : null;
        return insertAndReturnId("""
                INSERT INTO notification
                    (user_id, type, title, content, biz_type, biz_id, dedup_key,
                     is_read, read_at, created_at, updated_at, occurred_at)
                VALUES (?, 'TEST_NOTICE', '通知已读测试', '仅用于已读集成测试', 'USER', ?, ?, ?, ?, ?, ?, ?)
                """, ownerId, ownerId, "notice-read-it:" + UUID.randomUUID(),
                isRead, readAt, CREATED_AT, isRead == 1 ? readAt : CREATED_AT, CREATED_AT.minusHours(8));
    }

    private Map<String, Object> notificationRow(long notificationId) {
        return jdbcTemplate.queryForMap("SELECT * FROM notification WHERE id = ?", notificationId);
    }

    private List<Map<String, Object>> snapshot() {
        return jdbcTemplate.queryForList("SELECT * FROM notification WHERE user_id IN (?, ?) ORDER BY id",
                userId, otherUserId);
    }

    private boolean isNotification(Map<String, Object> row, long notificationId) {
        return ((Number) row.get("id")).longValue() == notificationId;
    }

    private long insertAndReturnId(String sql, Object... parameters) {
        var keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("测试数据插入后未返回主键");
        }
        return key.longValue();
    }

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    /** 为本测试的既有用户签发令牌，登录流程由独立JWT集成测试验证 */
    private String bearer() {
        return "Bearer " + jwtTokenIssuer.issueAccessToken(userId, SystemRole.USER, 0L).getTokenValue();
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
