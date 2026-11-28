package com.localhub.auth.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通过真实登录、过滤链、Controller和MySQL验证个人身份隔离及管理端角色授权
 *
 * <p>JWT使用独立临时密钥，数据库使用本机私有配置；专属数据随事务回滚
 * 两个候补任务均关闭，失败时不自动打印包含凭证的请求响应
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional(isolation = Isolation.READ_COMMITTED)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"
})
class JwtReservationListIT {

    private static final String PASSWORD = "Jwt-Reservation-Test!28";
    private static final String JWT_SECRET = newSecret();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtDecoder jwtDecoder;

    @Autowired
    private Clock clock;

    private String emailA;
    private String emailB;
    private Long userA;
    private Long userB;
    private Long categoryId;
    private Long venueId;
    private Long activityId;
    private Long sessionOne;
    private Long sessionTwo;
    private Long confirmedA;
    private Long cancelledA;
    private Long confirmedB;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        String passwordHash = passwordEncoder.encode(PASSWORD);
        emailA = "jwt-list-a+" + suffix + "@example.com";
        emailB = "jwt-list-b+" + suffix + "@example.com";
        userA = insertUser(emailA, passwordHash, "预约用户A");
        userB = insertUser(emailB, passwordHash, "预约用户B");
        categoryId = insertAndReturnId("INSERT INTO activity_category (name) VALUES (?)",
                "JWT列表分类-" + suffix);
        venueId = insertAndReturnId("""
                INSERT INTO venue (name, city, address, contact_phone)
                VALUES (?, '测试城市', '测试路28号', '10000000000')
                """, "JWT列表场馆-" + suffix);
        activityId = insertAndReturnId("""
                INSERT INTO activity
                    (category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '隔离测试简介', '仅用于JWT预约查询集成测试', 'PUBLISHED', ?)
                """, categoryId, venueId, userA, "JWT列表活动-" + suffix, now.minusDays(1));
        sessionOne = insertSession(now, 8);
        sessionTwo = insertSession(now.plusHours(1), 10);
        confirmedA = insertOrder(userA, sessionOne, "CONFIRMED", now.minusHours(1), null);
        cancelledA = insertOrder(userA, sessionTwo, "CANCELLED", now.minusHours(2), now.minusMinutes(90));
        // 其他用户的订单故意比A的更新，防止缺少用户条件时仍偶然得到正确顺序
        confirmedB = insertOrder(userB, sessionOne, "CONFIRMED", now.minusMinutes(5), null);
    }

    @Test
    void list_shouldUseJwtOwnerDespiteForgedHeaderAndQueryAndRemainReadOnly() throws Exception {
        var before = snapshot();

        JsonNode pageA = readPage(listRequest(login(emailA), userB));
        assertEquals(2, pageA.path("total").asLong());
        assertEquals(List.of(confirmedA, cancelledA), ids(pageA));

        JsonNode pageB = readPage(listRequest(login(emailB), userA));
        assertEquals(1, pageB.path("total").asLong());
        assertEquals(List.of(confirmedB), ids(pageB));
        assertEquals(before, snapshot());
    }

    @Test
    void list_shouldApplyStatusFilterOnlyWithinCurrentUserOrders() throws Exception {
        String token = login(emailA);

        JsonNode confirmed = readPage(listRequest(token, userB).param("status", "CONFIRMED"));
        assertEquals(1, confirmed.path("total").asLong());
        assertEquals(List.of(confirmedA), ids(confirmed));

        JsonNode cancelled = readPage(listRequest(token, userB).param("status", "CANCELLED"));
        assertEquals(1, cancelled.path("total").asLong());
        assertEquals(List.of(cancelledA), ids(cancelled));
    }

    @Test
    void list_shouldCountAndPageOnlyCurrentUserOrders() throws Exception {
        String token = login(emailA);

        JsonNode first = readPage(listRequest(token, userB).param("pageNum", "1").param("pageSize", "1"));
        assertEquals(2, first.path("total").asLong());
        assertEquals(2, first.path("totalPages").asLong());
        assertEquals(List.of(confirmedA), ids(first));

        JsonNode second = readPage(listRequest(token, userB).param("pageNum", "2").param("pageSize", "1"));
        assertEquals(2, second.path("total").asLong());
        assertEquals(List.of(cancelledA), ids(second));
    }

    @Test
    void list_shouldNotInheritPreviousAuthenticationWhenNextRequestHasNoToken() throws Exception {
        readPage(listRequest(login(emailA), userB));

        mockMvc.perform(get("/api/reservations").header("X-User-Id", userB)
                        .param("userId", userB.toString()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        assertEquals(List.of(confirmedB), ids(readPage(listRequest(login(emailB), userA))));
    }

    @Test
    void detail_shouldReadOnlyOwnedCurrentAndHistoricalOrdersAndRemainReadOnly() throws Exception {
        var before = snapshot();
        String tokenA = login(emailA);

        JsonNode confirmed = readDetail(detailRequest(tokenA, confirmedA, userB));
        assertEquals(confirmedA.longValue(), confirmed.path("id").asLong());
        assertEquals(sessionOne.longValue(), confirmed.path("sessionId").asLong());
        assertEquals(activityId.longValue(), confirmed.path("activityId").asLong());
        assertEquals("CONFIRMED", confirmed.path("status").asString());
        assertEquals(confirmed, readDetail(detailRequest(tokenA, confirmedA, userB)));

        JsonNode cancelled = readDetail(detailRequest(tokenA, cancelledA, userB));
        assertEquals(cancelledA.longValue(), cancelled.path("id").asLong());
        assertEquals(sessionTwo.longValue(), cancelled.path("sessionId").asLong());
        assertEquals("CANCELLED", cancelled.path("status").asString());
        assertFalse(cancelled.path("cancelledAt").isNull());

        JsonNode otherOwner = readDetail(detailRequest(login(emailB), confirmedB, userA));
        assertEquals(confirmedB.longValue(), otherOwner.path("id").asLong());
        assertEquals(before, snapshot());
    }

    @Test
    void detail_shouldRejectForeignOrderDespiteHeaderAndQueryClaimingItsOwner() throws Exception {
        var before = snapshot();

        mockMvc.perform(detailRequest(login(emailA), confirmedB, userB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("预约订单不存在"))
                .andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(detailRequest(login(emailB), confirmedA, userA))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.data").isEmpty());

        assertEquals(before, snapshot());
    }

    @Test
    void detail_shouldNotDistinguishForeignOrderFromMissingOrderInResponse() throws Exception {
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reservation_order WHERE id = ?", Integer.class, Long.MAX_VALUE));
        String token = login(emailA);
        String foreign = mockMvc.perform(detailRequest(token, confirmedB, userB))
                .andExpect(status().isNotFound()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        String missing = mockMvc.perform(detailRequest(token, Long.MAX_VALUE, userB))
                .andExpect(status().isNotFound()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertEquals(foreign, missing);
    }

    @Test
    void migration_shouldCreateForJwtOwnerAndKeepCapacityOnDuplicate() throws Exception {
        String token = login(emailA);
        JsonNode created = readSuccess(post("/api/reservations")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", userB).param("userId", userB.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("sessionId", sessionTwo, "userId", userB))));
        long orderId = created.path("id").asLong();
        assertTrue(orderId > 0);
        assertNotEquals(cancelledA.longValue(), orderId);
        assertEquals("CONFIRMED", created.path("status").asString());
        assertEquals(userA, jdbcTemplate.queryForObject(
                "SELECT user_id FROM reservation_order WHERE id = ?", Long.class, orderId));
        assertEquals(9, remainingCapacity(sessionTwo));
        assertEquals("CANCELLED", jdbcTemplate.queryForObject(
                "SELECT status FROM reservation_order WHERE id = ?", String.class, cancelledA));
        var afterCreation = snapshot();

        mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("X-User-Id", userB).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("sessionId", sessionTwo))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
        assertEquals(afterCreation, snapshot());
    }

    @Test
    void migration_shouldCancelOnlyOwnedReservationAndReleaseCapacityOnce() throws Exception {
        String token = login(emailA);
        var before = snapshot();
        mockMvc.perform(ownedPost("/api/reservations/" + confirmedB + "/cancel", token, userB))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(404));
        assertEquals(before, snapshot());

        JsonNode cancelled = readSuccess(ownedPost(
                "/api/reservations/" + confirmedA + "/cancel", token, userB));
        assertEquals("CANCELLED", cancelled.path("status").asString());
        assertFalse(cancelled.path("cancelledAt").isNull());
        assertEquals(9, remainingCapacity(sessionOne));
        assertEquals("CONFIRMED", jdbcTemplate.queryForObject(
                "SELECT status FROM reservation_order WHERE id = ?", String.class, confirmedB));
        var afterCancellation = snapshot();

        mockMvc.perform(ownedPost("/api/reservations/" + confirmedA + "/cancel", token, userB))
                .andExpect(status().isConflict());
        assertEquals(afterCancellation, snapshot());
    }

    @Test
    void migration_shouldApplyListAndCancelOnlyOwnedWaitlistWithoutRestoringCapacity() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        // 此场次只有一个名额且已被B占用，A只有一条取消的预约历史
        jdbcTemplate.update("UPDATE activity_session SET capacity = 1, remaining_capacity = 0 WHERE id = ?", sessionTwo);
        Long orderB = insertOrder(userB, sessionTwo, "CONFIRMED", now.minusMinutes(1), null);
        Long historicalB = insertAndReturnId("""
                INSERT INTO waitlist_entry (user_id, session_id, status, joined_at, processed_at)
                VALUES (?, ?, 'CANCELLED', ?, ?)
                """, userB, sessionTwo, now.minusHours(2), now.minusHours(1));
        String token = login(emailA);

        JsonNode waiting = readSuccess(ownedPost("/api/waitlists", token, userB)
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("sessionId", sessionTwo, "userId", userB))));
        long entryId = waiting.path("id").asLong();
        assertEquals("WAITING", waiting.path("status").asString());
        assertEquals(userA, jdbcTemplate.queryForObject(
                "SELECT user_id FROM waitlist_entry WHERE id = ?", Long.class, entryId));
        JsonNode pageA = readSuccess(get("/api/waitlists").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", userB).param("userId", userB.toString()));
        assertEquals(List.of(entryId), ids(pageA));
        JsonNode pageB = readSuccess(get("/api/waitlists")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + login(emailB))
                .header("X-User-Id", userA).param("userId", userA.toString()));
        assertEquals(List.of(historicalB), ids(pageB));
        var afterWaiting = snapshot();

        mockMvc.perform(ownedPost("/api/waitlists", token, userB).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("sessionId", sessionTwo))))
                .andExpect(status().isConflict());
        mockMvc.perform(ownedPost("/api/waitlists/" + historicalB + "/cancel", token, userB))
                .andExpect(status().isNotFound());
        assertEquals(afterWaiting, snapshot());

        JsonNode cancelled = readSuccess(ownedPost("/api/waitlists/" + entryId + "/cancel", token, userB));
        assertEquals("CANCELLED", cancelled.path("status").asString());
        assertEquals(0, remainingCapacity(sessionTwo));
        assertEquals("CONFIRMED", jdbcTemplate.queryForObject(
                "SELECT status FROM reservation_order WHERE id = ?", String.class, orderB));
        var afterCancellation = snapshot();
        mockMvc.perform(ownedPost("/api/waitlists/" + entryId + "/cancel", token, userB))
                .andExpect(status().isConflict());
        assertEquals(afterCancellation, snapshot());
    }

    @Test
    void migration_shouldIsolateNotificationListCountAndIdempotentRead() throws Exception {
        Long noticeA = insertNotification(userA, confirmedA);
        Long noticeB = insertNotification(userB, confirmedB);
        String token = login(emailA);
        JsonNode page = readSuccess(get("/api/notifications")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", userB).param("userId", userB.toString()).param("isRead", "0"));
        assertEquals(1, page.path("total").asLong());
        assertEquals(List.of(noticeA), ids(page));
        assertEquals(1, readSuccess(get("/api/notifications/unread-count")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).header("X-User-Id", userB)).asLong());
        var beforeForeignRead = snapshot();
        mockMvc.perform(ownedPost("/api/notifications/" + noticeB + "/read", token, userB))
                .andExpect(status().isNotFound());
        assertEquals(beforeForeignRead, snapshot());

        readSuccess(ownedPost("/api/notifications/" + noticeA + "/read", token, userB));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT is_read FROM notification WHERE id = ?", Integer.class, noticeA));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT is_read FROM notification WHERE id = ?", Integer.class, noticeB));
        var afterRead = snapshot();
        readSuccess(ownedPost("/api/notifications/" + noticeA + "/read", token, userB));
        assertEquals(afterRead, snapshot());
        assertEquals(0, readSuccess(get("/api/notifications/unread-count")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).asLong());
        assertEquals(1, readSuccess(get("/api/notifications/unread-count")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + login(emailB))).asLong());
    }

    @Test
    void migration_shouldRejectUnauthenticatedWritesWithoutBusinessChanges() throws Exception {
        Long notice = insertNotification(userA, confirmedA);
        var before = snapshot();
        for (String path : List.of("/api/reservations", "/api/reservations/" + confirmedA + "/cancel",
                "/api/waitlists", "/api/waitlists/1/cancel", "/api/notifications/" + notice + "/read")) {
            mockMvc.perform(post(path).header("X-User-Id", userA)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(JSON.writeValueAsString(Map.of("sessionId", sessionTwo))))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        }
        assertEquals(before, snapshot());
    }

    @Test
    void adminRole_shouldRejectOrdinaryUserBeforeAnyDatabaseWrite() throws Exception {
        assertEquals("USER", jdbcTemplate.queryForObject(
                "SELECT system_role FROM app_user WHERE id = ?", String.class, userA));
        var before = snapshot();
        mockMvc.perform(ownedPost("/api/admin/activities", login(emailA), userB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("categoryId", categoryId, "venueId", venueId,
                                "title", "不应被创建的活动", "summary", "简介", "description", "详情"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        assertEquals(before, snapshot());
    }

    @Test
    void adminRole_shouldUseDatabaseRoleAndPersistDraftForAuthenticatedAdmin() throws Exception {
        // 只修改本测试新建用户B的角色，不操作开发者已有账号
        jdbcTemplate.update("UPDATE app_user SET system_role = 'ADMIN' WHERE id = ?", userB);
        String userToken = loginWithClaimedRole(emailA, "ADMIN");
        String adminToken = loginWithClaimedRole(emailB, "USER");
        assertEquals(List.of("USER"), jwtDecoder.decode(userToken).getClaimAsStringList("roles"));
        assertEquals(List.of("ADMIN"), jwtDecoder.decode(adminToken).getClaimAsStringList("roles"));
        var beforeDeniedRequest = snapshot();

        mockMvc.perform(adminDraftRequest(userToken, userB, "普通用户不应创建"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        assertEquals(beforeDeniedRequest, snapshot());

        JsonNode draft = readSuccess(adminDraftRequest(adminToken, userA, "管理员角色测试活动"));
        long draftId = draft.path("id").asLong();
        assertTrue(draftId > 0);
        assertEquals(userB.longValue(), draft.path("creatorId").asLong());
        assertEquals("DRAFT", draft.path("status").asString());
        assertEquals(userB, jdbcTemplate.queryForObject(
                "SELECT creator_id FROM activity WHERE id = ?", Long.class, draftId));
        assertEquals("DRAFT", jdbcTemplate.queryForObject(
                "SELECT status FROM activity WHERE id = ?", String.class, draftId));
        assertEquals("管理员角色测试活动", jdbcTemplate.queryForObject(
                "SELECT title FROM activity WHERE id = ?", String.class, draftId));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity WHERE creator_id IN (?, ?)", Integer.class, userA, userB));
    }

    @Test
    void roleChangeInvalidatesOldLoginsAndAppliesNewRoleOnLogin() throws Exception {
        String originalUserToken = login(emailB);
        jdbcTemplate.update("UPDATE app_user SET system_role = 'ADMIN' WHERE id = ?", userB);
        mockMvc.perform(adminDraftRequest(originalUserToken, userA, "升权前的令牌"))
                .andExpect(status().isUnauthorized());
        String oldAdminToken = login(emailB);
        assertEquals(List.of("ADMIN"), jwtDecoder.decode(oldAdminToken).getClaimAsStringList("roles"));
        jdbcTemplate.update("UPDATE app_user SET system_role = 'USER' WHERE id = ?", userB);

        mockMvc.perform(adminDraftRequest(oldAdminToken, userA, "降权前的令牌"))
                .andExpect(status().isUnauthorized());
        String freshUserToken = login(emailB);
        assertEquals(List.of("USER"), jwtDecoder.decode(freshUserToken).getClaimAsStringList("roles"));
        var beforeDeniedRequest = snapshot();

        mockMvc.perform(adminDraftRequest(freshUserToken, userA, "降为普通用户后不应创建"))
                .andExpect(status().isForbidden());

        assertEquals(beforeDeniedRequest, snapshot());
    }

    @Test
    void management_shouldAllowAdminReadAcrossModulesAndKeepBusinessGuards() throws Exception {
        jdbcTemplate.update("UPDATE app_user SET system_role = 'ADMIN' WHERE id = ?", userB);
        String token = login(emailB);
        var before = snapshot();

        assertEquals(categoryId.longValue(), readSuccess(managementRequest("GET",
                "/api/admin/categories/" + categoryId, token)).path("id").asLong());
        assertEquals(venueId.longValue(), readSuccess(managementRequest("GET",
                "/api/admin/venues/" + venueId, token)).path("id").asLong());
        assertEquals(activityId.longValue(), readSuccess(managementRequest("GET",
                "/api/admin/activities/" + activityId, token)).path("id").asLong());
        JsonNode sessions = readSuccess(managementRequest("GET",
                "/api/admin/activities/" + activityId + "/sessions", token));
        assertEquals(2, sessions.size());
        assertEquals(sessionOne.longValue(), sessions.get(0).path("id").asLong());

        // 已通过ADMIN授权，但已发布的活动仍不能按删除草稿的规则删除
        mockMvc.perform(managementRequest("DELETE", "/api/admin/activities/" + activityId, token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("只有草稿活动可以删除"));
        mockMvc.perform(managementRequest("PUT", "/api/admin/activities/" + activityId
                        + "/sessions/" + sessionOne, token).contentType(MediaType.APPLICATION_JSON)
                        .content(managementSessionBody(10, "二层B厅")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("已发布场次本轮不支持调整预约窗口"));
        assertEquals(before, snapshot());
    }

    @Test
    void management_shouldRejectUserAcrossHttpMethodsWithoutChangingDatabase() throws Exception {
        String token = login(emailA);
        var before = snapshot();
        var attempts = List.of(
                managementRequest("GET", "/api/admin/categories", token),
                managementRequest("POST", "/api/admin/activities/" + activityId + "/cancel", token),
                managementRequest("PUT", "/api/admin/venues/" + venueId, token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"),
                managementRequest("PATCH", "/api/admin/activities/" + activityId, token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"不应修改\"}"),
                managementRequest("DELETE", "/api/admin/categories/" + categoryId, token)
        );
        for (var attempt : attempts) {
            mockMvc.perform(attempt.header("X-User-Id", userB).header("X-Role", "ADMIN"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        }
        assertEquals(before, snapshot());
    }

    @Test
    void management_shouldManageDraftAndSessionThroughPatchPutAndDelete() throws Exception {
        jdbcTemplate.update("UPDATE app_user SET system_role = 'ADMIN' WHERE id = ?", userB);
        String token = login(emailB);
        var before = snapshot();
        JsonNode draft = readSuccess(adminDraftRequest(token, userA, "管理权限草稿流程"));
        long draftId = draft.path("id").asLong();
        String activityPath = "/api/admin/activities/" + draftId;

        JsonNode changed = readSuccess(managementRequest("PATCH", activityPath, token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"管理权限修改后的草稿\"}"));
        assertEquals("管理权限修改后的草稿", changed.path("title").asString());
        assertEquals("管理权限修改后的草稿", jdbcTemplate.queryForObject(
                "SELECT title FROM activity WHERE id = ?", String.class, draftId));

        JsonNode session = readSuccess(managementRequest("POST", activityPath + "/sessions", token)
                .contentType(MediaType.APPLICATION_JSON).content(managementSessionBody(5, "二层A厅")));
        long sessionId = session.path("id").asLong();
        assertTrue(sessionId > 0);
        String sessionPath = activityPath + "/sessions/" + sessionId;
        JsonNode updated = readSuccess(managementRequest("PUT", sessionPath, token)
                .contentType(MediaType.APPLICATION_JSON).content(managementSessionBody(7, "二层B厅")));
        assertEquals(7, updated.path("capacity").asInt());
        assertEquals(7, updated.path("remainingCapacity").asInt());
        assertEquals(7, jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId));
        assertEquals("二层B厅", jdbcTemplate.queryForObject(
                "SELECT location_detail FROM activity_session WHERE id = ?", String.class, sessionId));

        readSuccess(managementRequest("DELETE", sessionPath, token));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity_session WHERE id = ?", Integer.class, sessionId));
        readSuccess(managementRequest("DELETE", activityPath, token));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM activity WHERE id = ?", Integer.class, draftId));
        assertEquals(before, snapshot());
    }

    private MockHttpServletRequestBuilder managementRequest(String method, String path, String token) {
        return request(HttpMethod.valueOf(method), path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private String managementSessionBody(int capacity, String location) {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        return JSON.writeValueAsString(Map.of("startTime", now.plusDays(3).toString(),
                "endTime", now.plusDays(3).plusHours(2).toString(),
                "bookingStartTime", now.minusHours(1).toString(),
                "bookingEndTime", now.plusDays(2).toString(), "capacity", capacity, "locationDetail", location));
    }

    private String loginWithClaimedRole(String email, String claimedRole) throws Exception {
        JsonNode response = readSuccess(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("email", email, "password", PASSWORD,
                        "roles", List.of(claimedRole), "systemRole", claimedRole))));
        String token = response.path("accessToken").asString();
        assertFalse(token.isBlank());
        return token;
    }

    private MockHttpServletRequestBuilder adminDraftRequest(String token, Long forgedCreator, String title)
            throws Exception {
        return ownedPost("/api/admin/activities", token, forgedCreator)
                .param("creatorId", forgedCreator.toString()).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("categoryId", categoryId, "venueId", venueId,
                        "title", title, "summary", "管理员授权测试简介", "description", "仅用于独立集成测试",
                        "creatorId", forgedCreator)));
    }

    private Long insertNotification(Long owner, Long orderId) {
        return insertAndReturnId("""
                INSERT INTO notification (user_id, type, title, content, biz_type, biz_id, dedup_key, occurred_at)
                VALUES (?, 'WAITLIST_SUCCESS', '候补成功', 'JWT身份隔离测试', 'RESERVATION_ORDER', ?, ?, UTC_TIMESTAMP(3))
                """, owner, orderId, "JWT-MIGRATION:" + UUID.randomUUID());
    }

    private int remainingCapacity(Long sessionId) {
        return jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId);
    }

    private MockHttpServletRequestBuilder ownedPost(String path, String token, Long forgedUserId) {
        return post(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", forgedUserId).param("userId", forgedUserId.toString());
    }

    private JsonNode readSuccess(MockHttpServletRequestBuilder request) throws Exception {
        var result = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false))).andReturn();
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private MockHttpServletRequestBuilder detailRequest(String token, Long orderId, Long forgedUserId) {
        return get("/api/reservations/{reservationId}", orderId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", forgedUserId).param("userId", forgedUserId.toString());
    }

    private JsonNode readDetail(MockHttpServletRequestBuilder request) throws Exception {
        var result = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false)))
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private String login(String email) throws Exception {
        var result = mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accessToken").isString()).andReturn();
        String token = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("accessToken").asString();
        assertFalse(token.isBlank());
        return token;
    }

    private MockHttpServletRequestBuilder listRequest(String token, Long forgedUserId) {
        return get("/api/reservations").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", forgedUserId).param("userId", forgedUserId.toString());
    }

    private JsonNode readPage(MockHttpServletRequestBuilder request) throws Exception {
        var result = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.records").isArray())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false)))
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private List<Long> ids(JsonNode page) {
        return page.path("records").valueStream().map(row -> row.path("id").asLong()).toList();
    }

    private Long insertUser(String email, String passwordHash, String displayName) {
        return insertAndReturnId("INSERT INTO app_user (email, password_hash, display_name) VALUES (?, ?, ?)",
                email, passwordHash, displayName);
    }

    private Long insertSession(LocalDateTime now, int remaining) {
        return insertAndReturnId("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time, booking_end_time,
                     capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, 10, ?, 'SCHEDULED')
                """, activityId, now.plusDays(2), now.plusDays(2).plusHours(2),
                now.minusDays(1), now.plusDays(1), remaining);
    }

    private Long insertOrder(Long owner, Long sessionId, String status,
                             LocalDateTime reservedAt, LocalDateTime cancelledAt) {
        return insertAndReturnId("""
                INSERT INTO reservation_order (user_id, session_id, status, reserved_at, cancelled_at)
                VALUES (?, ?, ?, ?, ?)
                """, owner, sessionId, status, reservedAt, cancelledAt);
    }

    private Long insertAndReturnId(String sql, Object... parameters) {
        var keys = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            return statement;
        }, keys);
        Number key = keys.getKey();
        assertNotNull(key, "测试数据插入后应取得自增ID");
        return key.longValue();
    }

    private Map<String, List<Map<String, Object>>> snapshot() {
        return Map.of(
                "users", jdbcTemplate.queryForList("SELECT * FROM app_user WHERE id IN (?, ?) ORDER BY id", userA, userB),
                "orders", jdbcTemplate.queryForList("SELECT * FROM reservation_order WHERE user_id IN (?, ?) ORDER BY id", userA, userB),
                "sessions", jdbcTemplate.queryForList("SELECT * FROM activity_session WHERE id IN (?, ?) ORDER BY id", sessionOne, sessionTwo),
                "waitlists", jdbcTemplate.queryForList("SELECT * FROM waitlist_entry WHERE user_id IN (?, ?) ORDER BY id", userA, userB),
                "notifications", jdbcTemplate.queryForList("SELECT * FROM notification WHERE user_id IN (?, ?) ORDER BY id", userA, userB),
                "activities", jdbcTemplate.queryForList("SELECT * FROM activity WHERE creator_id IN (?, ?) ORDER BY id", userA, userB),
                "categories", jdbcTemplate.queryForList("SELECT * FROM activity_category WHERE id = ?", categoryId),
                "venues", jdbcTemplate.queryForList("SELECT * FROM venue WHERE id = ?", venueId)
        );
    }

    @AfterTransaction
    void verifyFixturesWereRolledBack() {
        if (userA == null) {
            return;
        }
        assertAll(
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app_user WHERE id IN (?, ?)", Integer.class, userA, userB)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM activity_category WHERE id = ?", Integer.class, categoryId)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM venue WHERE id = ?", Integer.class, venueId)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM activity WHERE id = ?", Integer.class, activityId)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM activity WHERE creator_id IN (?, ?)", Integer.class, userA, userB)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM activity_session WHERE id IN (?, ?)", Integer.class, sessionOne, sessionTwo)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM reservation_order WHERE user_id IN (?, ?)", Integer.class, userA, userB)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM waitlist_entry WHERE user_id IN (?, ?)", Integer.class, userA, userB)),
                () -> assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification WHERE user_id IN (?, ?)", Integer.class, userA, userB))
        );
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
