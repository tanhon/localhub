package com.localhub.notification.integration;

import com.localhub.user.domain.SystemRole;

import com.localhub.auth.jwt.JwtTokenIssuer;

import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.service.NotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实MySQL验证通知归属、筛选、稳定排序和查询只读行为
 *
 * <p>MockMvc请求使用真实Controller和Service，不启动网络服务器，不为测试开启外层事务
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
class NotificationListIT {
    private static final String JWT_SECRET = newSecret();
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 10, 24, 12, 0);

    private final JdbcTemplate jdbcTemplate;
    private final NotificationService notificationService;
    private final MockMvc mockMvc;
    private final JwtTokenIssuer jwtTokenIssuer;

    private Long userId;
    private Long otherUserId;
    private long oldUnreadId;
    private long sameTimeReadId;
    private long latestUnreadId;
    private long foreignId;

    @Autowired
    NotificationListIT(JdbcTemplate jdbcTemplate, NotificationService notificationService, MockMvc mockMvc, JwtTokenIssuer jwtTokenIssuer) {
        this.jdbcTemplate = jdbcTemplate;
        this.notificationService = notificationService;
        this.mockMvc = mockMvc;
        this.jwtTokenIssuer = jwtTokenIssuer;
    }

    @BeforeEach
    void setUp() {
        String token = UUID.randomUUID().toString();
        userId = insertUser("notice-list-" + token + "@example.com");
        otherUserId = insertUser("notice-other-" + token + "@example.com");
        oldUnreadId = insertNotification(userId, 0, CREATED_AT.minusHours(2), "较早未读");
        sameTimeReadId = insertNotification(userId, 1, CREATED_AT, "同时间已读");
        latestUnreadId = insertNotification(userId, 0, CREATED_AT, "同时间后插入");
        // 其他用户的通知更新，也不能进入当前用户的列表或总数
        foreignId = insertNotification(otherUserId, 0, CREATED_AT.plusDays(1), "其他用户");
    }

    @Test
    @DisplayName("只返回本人的通知，并映射业务关联、时间和已读字段")
    void listNotifications_shouldIsolateUserAndMapDatabaseColumns() {
        var before = snapshot();

        var response = notificationService.listNotifications(userId, new NotificationQuery(null, 1, 10));

        assertEquals(3, response.total());
        assertEquals(List.of(latestUnreadId, sameTimeReadId, oldUnreadId),
                response.records().stream().map(record -> record.id()).toList());
        var first = response.records().getFirst();
        assertAll(
                () -> assertEquals("TEST_NOTICE", first.type()),
                () -> assertEquals("同时间后插入", first.title()),
                () -> assertEquals("仅用于通知列表集成测试", first.content()),
                () -> assertEquals("USER", first.bizType()),
                () -> assertEquals(userId, first.bizId()),
                () -> assertEquals(0, first.isRead()),
                () -> assertNull(first.readAt()),
                () -> assertEquals(CREATED_AT, first.createdAt()),
                () -> assertEquals(CREATED_AT.plusMinutes(1), response.records().get(1).readAt()));
        var otherPage = notificationService.listNotifications(otherUserId, new NotificationQuery(null, 1, 10));
        assertEquals(1, otherPage.total());
        assertEquals(foreignId, otherPage.records().getFirst().id());
        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    @DisplayName("已读筛选对总数和列表使用相同规则")
    void listNotifications_shouldFilterBothCountAndRecords(int isRead) {
        var before = snapshot();

        var response = notificationService.listNotifications(userId, new NotificationQuery(isRead, 1, 10));

        var expectedIds = isRead == 0
                ? List.of(latestUnreadId, oldUnreadId) : List.of(sameTimeReadId);
        assertEquals(expectedIds.size(), response.total());
        assertEquals(expectedIds, response.records().stream().map(record -> record.id()).toList());
        assertTrue(response.records().stream().allMatch(record -> record.isRead() == isRead));
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("静态数据按创建时间和ID稳定分批，越过末页返回空数组")
    void listNotifications_shouldReturnStableNonOverlappingBatches() {
        var before = snapshot();
        List<Long> loadedIds = new ArrayList<>();

        for (int pageNum = 1; pageNum <= 3; pageNum++) {
            var response = notificationService.listNotifications(userId, new NotificationQuery(null, pageNum, 1));
            assertEquals(3, response.total());
            assertEquals(3, response.totalPages());
            assertEquals(1, response.records().size());
            loadedIds.add(response.records().getFirst().id());
        }
        var end = notificationService.listNotifications(userId, new NotificationQuery(null, 4, 1));

        assertEquals(List.of(latestUnreadId, sameTimeReadId, oldUnreadId), loadedIds);
        assertEquals(3, new HashSet<>(loadedIds).size());
        assertEquals(3, end.total());
        assertEquals(List.of(), end.records());
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("当前用户没有匹配状态时返回空页，不借用其他用户的数据")
    void listNotifications_shouldReturnEmptyPageWhenNoMatchingStatus() {
        var response = notificationService.listNotifications(otherUserId, new NotificationQuery(1, null, null));

        assertEquals(0, response.total());
        assertEquals(0, response.totalPages());
        assertEquals(1, response.pageNum());
        assertEquals(10, response.pageSize());
        assertEquals(List.of(), response.records());
    }

    @Test
    @DisplayName("真实HTTP查询绑定URL参数，不自动修改已读状态和更新时间")
    void getNotifications_shouldBindAndRemainReadOnly() throws Exception {
        var before = snapshot();

        for (int request = 0; request < 2; request++) {
            mockMvc.perform(get("/api/notifications").header(HttpHeaders.AUTHORIZATION, bearer()).header("X-User-Id", otherUserId)
                            .param("isRead", "0").param("pageNum", "1").param("pageSize", "1")
                            .param("userId", String.valueOf(otherUserId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(2))
                    .andExpect(jsonPath("$.data.records[0].id").value(latestUnreadId))
                    .andExpect(jsonPath("$.data.records[0].isRead").value(0))
                    .andExpect(jsonPath("$.data.records[0].userId").doesNotExist())
                    .andExpect(jsonPath("$.data.records[0].dedupKey").doesNotExist());
        }

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("未登录请求由安全过滤链返回401，不进入Service")
    void getNotifications_shouldRejectMissingIdentity() throws Exception {
        var before = snapshot();

        mockMvc.perform(get("/api/notifications"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        assertEquals(before, snapshot());
    }

    @AfterEach
    void tearDown() {
        // 两个用户均由本测试新建，先清理其通知，再清理用户
        if (otherUserId != null) {
            jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", otherUserId);
            jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", otherUserId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", userId);
        }
    }

    private long insertUser(String email) {
        return insertAndReturnId("""
                INSERT INTO app_user (email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', '通知查询测试用户', 'USER', 'ENABLED')
                """, email);
    }

    private long insertNotification(Long ownerId, int isRead, LocalDateTime createdAt, String title) {
        LocalDateTime readAt = isRead == 1 ? CREATED_AT.plusMinutes(1) : null;
        return insertAndReturnId("""
                INSERT INTO notification
                    (user_id, type, title, content, biz_type, biz_id, dedup_key,
                     is_read, read_at, created_at, updated_at, occurred_at)
                VALUES (?, 'TEST_NOTICE', ?, '仅用于通知列表集成测试', 'USER', ?, ?, ?, ?, ?, ?, ?)
                """, ownerId, title, ownerId, "notice-list-it:" + UUID.randomUUID(),
                isRead, readAt, createdAt, isRead == 1 ? readAt : createdAt, createdAt.minusHours(8));
    }

    private List<Map<String, Object>> snapshot() {
        return jdbcTemplate.queryForList("""
                SELECT * FROM notification WHERE user_id IN (?, ?) ORDER BY id
                """, userId, otherUserId);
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
