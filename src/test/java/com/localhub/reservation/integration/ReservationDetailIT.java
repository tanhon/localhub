package com.localhub.reservation.integration;

import com.localhub.user.domain.SystemRole;

import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.service.NotificationService;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.service.ReservationService;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实MySQL和MVC请求验证预约详情及候补成功通知的订单关联
 *
 * <p>不为测试开启外层事务，关闭后台任务，只创建和清理本测试专属的数据
 * 这里模拟前端请求顺序，不代表已验证浏览器页面点击或路由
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
class ReservationDetailIT {
    private static final String JWT_SECRET = newSecret();

    private final JdbcTemplate jdbcTemplate;
    private final ReservationService reservationService;
    private final WaitlistAllocationService allocationService;
    private final NotificationService notificationService;
    private final MockMvc mockMvc;
    private final Clock clock;
    private final JwtTokenIssuer jwtTokenIssuer;

    private Long userId;
    private Long otherUserId;
    private Long categoryId;
    private Long venueId;
    private Long activityId;
    private Long sessionId;
    private LocalDateTime now;
    private String venueName;
    private String activityTitle;

    @Autowired
    ReservationDetailIT(JdbcTemplate jdbcTemplate, ReservationService reservationService,
                        WaitlistAllocationService allocationService, NotificationService notificationService,
                        MockMvc mockMvc, Clock clock, JwtTokenIssuer jwtTokenIssuer) {
        this.jdbcTemplate = jdbcTemplate;
        this.reservationService = reservationService;
        this.allocationService = allocationService;
        this.notificationService = notificationService;
        this.mockMvc = mockMvc;
        this.clock = clock;
        this.jwtTokenIssuer = jwtTokenIssuer;
    }

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @BeforeEach
    void setUp() {
        String token = UUID.randomUUID().toString();
        now = LocalDateTime.now(clock).withNano(0);
        userId = insertUser("detail-it-" + token + "@example.com");
        otherUserId = insertUser("detail-other-it-" + token + "@example.com");
        categoryId = insertAndReturnId("""
                INSERT INTO activity_category (name, sort_order, status)
                VALUES (?, 0, 'ENABLED')
                """, "预约详情分类-" + token);
        venueName = "预约详情场馆-" + token;
        venueId = insertAndReturnId("""
                INSERT INTO venue (name, city, district, address, contact_phone, status)
                VALUES (?, '测试城市', '中心区', '测试路100号', '10000000000', 'ENABLED')
                """, venueName);
        activityTitle = "预约详情活动-" + token;
        activityId = insertAndReturnId("""
                INSERT INTO activity
                    (category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '详情测试简介', '仅用于预约详情集成测试', 'PUBLISHED', ?)
                """, categoryId, venueId, userId, activityTitle, now.minusDays(1));
        sessionId = insertAndReturnId("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time, booking_end_time,
                     location_detail, capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, '二层203活动室', 2, 2, 'SCHEDULED')
                """, activityId, now.plusDays(2), now.plusDays(2).plusHours(2),
                now.minusDays(1), now.plusDays(1));
    }

    @Test
    @DisplayName("普通预约创建后能查询本人详情，字段映射完整且重复GET不写库")
    void getReservationDetail_shouldReturnCreatedReservationAndRemainReadOnly() throws Exception {
        var order = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        var before = snapshot();

        for (int request = 0; request < 2; request++) {
            mockMvc.perform(detailRequest(order.id())
                            .header("X-User-Id", userId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.id").value(order.id()))
                    .andExpect(jsonPath("$.data.sessionId").value(sessionId))
                    .andExpect(jsonPath("$.data.activityId").value(activityId))
                    .andExpect(jsonPath("$.data.activityTitle").value(activityTitle))
                    .andExpect(jsonPath("$.data.venueName").value(venueName))
                    .andExpect(jsonPath("$.data.city").value("测试城市"))
                    .andExpect(jsonPath("$.data.district").value("中心区"))
                    .andExpect(jsonPath("$.data.address").value("测试路100号"))
                    .andExpect(jsonPath("$.data.locationDetail").value("二层203活动室"))
                    .andExpect(jsonPath("$.data.startTime").value(iso(now.plusDays(2))))
                    .andExpect(jsonPath("$.data.endTime").value(iso(now.plusDays(2).plusHours(2))))
                    .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                    .andExpect(jsonPath("$.data.reservedAt").isNotEmpty())
                    .andExpect(jsonPath("$.data.cancelledAt").isEmpty())
                    .andExpect(jsonPath("$.data.userId").doesNotExist())
                    .andExpect(jsonPath("$.data.creatorId").doesNotExist())
                    .andExpect(jsonPath("$.data.activeMarker").doesNotExist())
                    .andExpect(jsonPath("$.data.createdAt").doesNotExist())
                    .andExpect(jsonPath("$.data.updatedAt").doesNotExist());
        }

        assertEquals(1, remainingCapacity());
        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = {"CANCELLED", "COMPLETED"})
    @DisplayName("已截止或活动已取消也能查询本人的取消及完成历史")
    void getReservationDetail_shouldKeepClosedReservationHistory(ReservationStatus orderStatus) throws Exception {
        LocalDateTime reservedAt = now.minusDays(2).minusHours(1);
        LocalDateTime cancelledAt = orderStatus == ReservationStatus.CANCELLED ? now.minusDays(2) : null;
        long orderId = insertOrder(userId, orderStatus, reservedAt, cancelledAt);
        jdbcTemplate.update("""
                UPDATE activity_session
                SET start_time = ?, end_time = ?, booking_start_time = ?, booking_end_time = ?,
                    status = ?, remaining_capacity = ?
                WHERE id = ?
                """, now.minusDays(1), now.minusDays(1).plusHours(2), now.minusDays(3), now.minusDays(2),
                orderStatus == ReservationStatus.CANCELLED ? "CANCELLED" : "SCHEDULED",
                orderStatus == ReservationStatus.CANCELLED ? 2 : 1, sessionId);
        if (orderStatus == ReservationStatus.CANCELLED) {
            jdbcTemplate.update("UPDATE activity SET status = 'CANCELLED' WHERE id = ?", activityId);
        }
        var before = snapshot();

        var result = mockMvc.perform(detailRequest(orderId)
                        .header("X-User-Id", userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(orderId))
                .andExpect(jsonPath("$.data.status").value(orderStatus.name()))
                .andExpect(jsonPath("$.data.reservedAt").value(iso(reservedAt)))
                .andExpect(jsonPath("$.data.startTime").value(iso(now.minusDays(1))))
                .andExpect(jsonPath("$.data.activityTitle").value(activityTitle));
        if (cancelledAt == null) {
            result.andExpect(jsonPath("$.data.cancelledAt").isEmpty());
        } else {
            result.andExpect(jsonPath("$.data.cancelledAt").value(iso(cancelledAt)));
        }

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("他人订单返回404，请求头和查询参数不能覆盖JWT身份")
    void getReservationDetail_shouldRejectForeignOrderAndIgnoreQueryIdentity() throws Exception {
        var foreignOrder = reservationService.createReservation(otherUserId, new CreateReservationRequest(sessionId), "0");
        assertEquals(foreignOrder.id(),
                reservationService.getReservationDetail(otherUserId, foreignOrder.id()).id());
        var before = snapshot();

        mockMvc.perform(detailRequest(foreignOrder.id())
                        .header("X-User-Id", otherUserId).param("userId", String.valueOf(otherUserId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("预约订单不存在"))
                .andExpect(jsonPath("$.data").isEmpty());

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("不存在的订单同样返回404，不产生任何业务写入")
    void getReservationDetail_shouldReturnNotFoundForMissingOrder() throws Exception {
        long missingId = insertOrder(userId, ReservationStatus.CANCELLED, now.minusHours(2), now.minusHours(1));
        jdbcTemplate.update("DELETE FROM reservation_order WHERE id = ? AND user_id = ?", missingId, userId);
        var before = snapshot();

        mockMvc.perform(detailRequest(missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("预约订单不存在"));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("缺少身份时返回401，单独传查询参数userId也不能登录")
    void getReservationDetail_shouldRequireBearerToken() throws Exception {
        var order = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        var before = snapshot();

        mockMvc.perform(get("/api/reservations/{reservationId}", order.id())
                        .param("userId", String.valueOf(userId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("当前不保存订单快照，详情展示修改后的关联场馆信息")
    void getReservationDetail_shouldShowCurrentVenueInformation() throws Exception {
        var order = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        mockMvc.perform(detailRequest(order.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.venueName").value(venueName));
        jdbcTemplate.update("UPDATE venue SET name = ?, address = ? WHERE id = ?",
                venueName + "-更新", "测试路200号", venueId);
        var before = snapshot();

        mockMvc.perform(detailRequest(order.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.venueName").value(venueName + "-更新"))
                .andExpect(jsonPath("$.data.address").value("测试路200号"));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("可空的区县和场内位置不影响本人订单查询")
    void getReservationDetail_shouldMapNullableLocationFields() throws Exception {
        var order = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        jdbcTemplate.update("UPDATE venue SET district = NULL WHERE id = ?", venueId);
        jdbcTemplate.update("UPDATE activity_session SET location_detail = NULL WHERE id = ?", sessionId);
        var before = snapshot();

        mockMvc.perform(detailRequest(order.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.district").isEmpty())
                .andExpect(jsonPath("$.data.locationDetail").isEmpty())
                .andExpect(jsonPath("$.data.address").value("测试路100号"));

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("真实候补转正生成通知，按通知bizId查看订单后可独立标记已读")
    void waitlistSuccessNotification_shouldLinkToOwnedDetailWithoutImplicitMarkRead() throws Exception {
        // 模拟名额刚被释放、队列仍有WAITING用户的场景
        long entryId = insertAndReturnId("""
                INSERT INTO waitlist_entry (user_id, session_id, status, joined_at)
                VALUES (?, ?, 'WAITING', ?)
                """, userId, sessionId, now.minusMinutes(5));
        assertTrue(allocationService.allocateOne(sessionId));
        Long generatedOrderId = jdbcTemplate.queryForObject(
                "SELECT reservation_order_id FROM waitlist_entry WHERE id = ?", Long.class, entryId);
        var noticePage = notificationService.listNotifications(userId, new NotificationQuery(0, 1, 10));
        assertEquals(1, noticePage.total());
        var notice = noticePage.records().getFirst();
        assertEquals("WAITLIST_SUCCESS", notice.type());
        assertEquals("RESERVATION_ORDER", notice.bizType());
        assertEquals(generatedOrderId, notice.bizId());
        var beforeViewing = snapshot();

        mockMvc.perform(get("/api/notifications")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + jwtTokenIssuer.issueAccessToken(userId, SystemRole.USER, 0L).getTokenValue())
                        .header("X-User-Id", otherUserId).param("isRead", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].id").value(notice.id()))
                .andExpect(jsonPath("$.data.records[0].bizType").value("RESERVATION_ORDER"))
                .andExpect(jsonPath("$.data.records[0].bizId").value(generatedOrderId));
        // 使用真实通知给出的订单ID，而不是把通知ID当成订单ID
        for (int request = 0; request < 2; request++) {
            mockMvc.perform(detailRequest(notice.bizId())
                            .header("X-User-Id", userId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(generatedOrderId))
                    .andExpect(jsonPath("$.data.sessionId").value(sessionId))
                    .andExpect(jsonPath("$.data.activityTitle").value(activityTitle))
                    .andExpect(jsonPath("$.data.status").value("CONFIRMED"));
        }
        assertEquals(1, notificationService.countUnread(userId));
        assertEquals(1, remainingCapacity());
        assertEquals(beforeViewing, snapshot());

        mockMvc.perform(post("/api/notifications/{notificationId}/read", notice.id())
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + jwtTokenIssuer.issueAccessToken(userId, SystemRole.USER, 0L).getTokenValue())
                        .header("X-User-Id", otherUserId))
                .andExpect(status().isOk());
        assertEquals(0, notificationService.countUnread(userId));
        var afterMarkRead = snapshot();
        for (var section : beforeViewing.entrySet()) {
            if (!section.getKey().equals("notifications")) {
                assertEquals(section.getValue(), afterMarkRead.get(section.getKey()), section.getKey());
            }
        }
    }

    @Test
    @DisplayName("取消后重新预约生成不同订单，两份详情均可独立查看")
    void getReservationDetail_shouldKeepOldAndNewOrderAfterRebooking() throws Exception {
        var oldOrder = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        reservationService.cancelReservation(userId, oldOrder.id(), "0");
        var newOrder = reservationService.createReservation(userId, new CreateReservationRequest(sessionId), "0");
        assertNotEquals(oldOrder.id(), newOrder.id());
        var before = snapshot();

        mockMvc.perform(detailRequest(oldOrder.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(oldOrder.id()))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.cancelledAt").isNotEmpty());
        mockMvc.perform(detailRequest(newOrder.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(newOrder.id()))
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.cancelledAt").isEmpty());

        assertEquals(before, snapshot());
    }

    @AfterEach
    void tearDown() {
        // 清理范围仅包含本测试创建的用户和场次，按外键依赖顺序删除
        for (Long ownerId : new Long[]{userId, otherUserId}) {
            if (ownerId != null) {
                jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", ownerId);
            }
        }
        if (sessionId != null) {
            jdbcTemplate.update("DELETE FROM waitlist_entry WHERE session_id = ?", sessionId);
            jdbcTemplate.update("DELETE FROM reservation_order WHERE session_id = ?", sessionId);
            jdbcTemplate.update("DELETE FROM activity_session WHERE id = ?", sessionId);
        }
        if (activityId != null) {
            jdbcTemplate.update("DELETE FROM activity WHERE id = ?", activityId);
        }
        if (venueId != null) {
            jdbcTemplate.update("DELETE FROM venue WHERE id = ?", venueId);
        }
        if (categoryId != null) {
            jdbcTemplate.update("DELETE FROM activity_category WHERE id = ?", categoryId);
        }
        for (Long ownerId : new Long[]{userId, otherUserId}) {
            if (ownerId != null) {
                jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", ownerId);
            }
        }
    }

    /** 为既有详情用例签发测试身份，不在此重复验证登录 */
    private MockHttpServletRequestBuilder detailRequest(Long orderId) {
        return get("/api/reservations/{reservationId}", orderId)
                .header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + jwtTokenIssuer.issueAccessToken(userId, SystemRole.USER, 0L).getTokenValue());
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private long insertUser(String email) {
        return insertAndReturnId("""
                INSERT INTO app_user (email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', '预约详情测试用户', 'USER', 'ENABLED')
                """, email);
    }

    private long insertOrder(Long ownerId, ReservationStatus orderStatus,
                             LocalDateTime reservedAt, LocalDateTime cancelledAt) {
        return insertAndReturnId("""
                INSERT INTO reservation_order
                    (user_id, session_id, status, reserved_at, cancelled_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, ownerId, sessionId, orderStatus.name(), reservedAt, cancelledAt, reservedAt,
                cancelledAt == null ? reservedAt : cancelledAt);
    }

    /** 查询前后比较完整行，确认订单、名额、通知和关联资料都未被GET修改 */
    private Map<String, List<Map<String, Object>>> snapshot() {
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("users", jdbcTemplate.queryForList("SELECT * FROM app_user WHERE id IN (?, ?) ORDER BY id",
                userId, otherUserId));
        rows.put("category", jdbcTemplate.queryForList("SELECT * FROM activity_category WHERE id = ?", categoryId));
        rows.put("venue", jdbcTemplate.queryForList("SELECT * FROM venue WHERE id = ?", venueId));
        rows.put("activity", jdbcTemplate.queryForList("SELECT * FROM activity WHERE id = ?", activityId));
        rows.put("session", jdbcTemplate.queryForList("SELECT * FROM activity_session WHERE id = ?", sessionId));
        rows.put("orders", jdbcTemplate.queryForList(
                "SELECT * FROM reservation_order WHERE session_id = ? ORDER BY id", sessionId));
        rows.put("waitlist", jdbcTemplate.queryForList(
                "SELECT * FROM waitlist_entry WHERE session_id = ? ORDER BY id", sessionId));
        rows.put("notifications", jdbcTemplate.queryForList(
                "SELECT * FROM notification WHERE user_id IN (?, ?) ORDER BY id", userId, otherUserId));
        return rows;
    }

    private int remainingCapacity() {
        return jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId);
    }

    private String iso(LocalDateTime value) {
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(value);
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
}
