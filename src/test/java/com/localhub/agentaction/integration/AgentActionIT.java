package com.localhub.agentaction.integration;

import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.hotreservation.domain.HotCommand.Kind;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.service.HotReservationService;
import com.localhub.user.domain.SystemRole;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.security.SecureRandom;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过真实 JWT、HTTP 路由和隔离的 MySQL 库验证操作账本。 */
@Tag("integration")
@ActiveProfiles("local")
@ContextConfiguration(initializers = AgentActionIT.IsolatedSchemaInitializer.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.hot-reservation.enabled=false"
})
class AgentActionIT {
    private static final String PATH = "/api/agent-actions";
    private static final String SCHEMA_PREFIX = "localhub_agent_action_it_";
    private static final String JWT_SECRET = newJwtSecret();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private JwtTokenIssuer issuer;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SqlSessionFactory sqlSessionFactory;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private TokenRevocationService tokenRevocationService;
    @MockitoBean private HotReservationService hotReservationService;

    private long userId;
    private long otherUserId;
    private long activityId;
    private long sessionId;
    private LocalDateTime now;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @BeforeEach
    void setUp() {
        assertTrue(jdbc.queryForObject("SELECT DATABASE()", String.class).startsWith(SCHEMA_PREFIX));
        String suffix = UUID.randomUUID().toString();
        String passwordHash = passwordEncoder.encode("AgentAction-IT-Original");
        now = LocalDateTime.now(clock).withNano(0);
        userId = insertUser("owner-" + suffix, passwordHash);
        otherUserId = insertUser("other-" + suffix, passwordHash);
        long categoryId = insert("INSERT INTO activity_category (name) VALUES (?)", "Agent-" + suffix);
        long venueId = insert("""
                INSERT INTO venue (name, city, address, contact_phone)
                VALUES ('操作账本测试场馆', '测试市', '测试路1号', '12345678')
                """);
        activityId = insert("""
                INSERT INTO activity (category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, '操作账本测试活动', '测试简介', '测试描述', 'PUBLISHED', ?)
                """, categoryId, venueId, userId, now.minusDays(1));
        sessionId = insertSession(now.plusDays(2));
    }

    @Test
    void concurrentPrepareStoresOneStableSnapshotAndRejectsDifferentParameters() throws Exception {
        String bearer = bearer(userId, 0L);
        int requests = 6;
        var start = new CyclicBarrier(requests);
        List<Callable<JsonNode>> tasks = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            tasks.add(() -> {
                start.await(10, TimeUnit.SECONDS);
                return prepare(bearer, "concurrent-prepare", sessionId);
            });
        }

        JsonNode snapshot;
        try (var executor = Executors.newFixedThreadPool(requests)) {
            var responses = executor.invokeAll(tasks, 20, TimeUnit.SECONDS);
            snapshot = responses.getFirst().get();
            for (var response : responses) {
                assertEquals(snapshot, response.get());
            }
        }

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_action WHERE user_id = ? AND prepare_request_id = 'concurrent-prepare'
                """, Integer.class, userId));
        assertEquals("PENDING", snapshot.path("status").asString());
        assertEquals("操作账本测试活动", snapshot.path("card").path("activityTitle").asString());
        assertEquals("操作账本测试场馆", snapshot.path("card").path("venueName").asString());
        assertEquals(2, snapshot.path("card").path("remainingCapacitySnapshot").asInt());
        assertEquals(now.plusDays(2).atZone(clock.getZone()).toInstant(),
                Instant.parse(snapshot.path("card").path("startsAt").asString()));
        assertEquals(2, jdbc.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM reservation_order WHERE session_id = ?", Integer.class, sessionId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM waitlist_entry WHERE session_id = ?", Integer.class, sessionId));
        Instant expiresAt = Instant.parse(snapshot.path("expiresAt").asString());
        assertEquals(Duration.ofMinutes(5), Duration.between(
                Instant.parse(snapshot.path("createdAt").asString()), expiresAt));
        assertEquals(LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC), jdbc.queryForObject(
                "SELECT expires_at FROM agent_action WHERE id = ?", LocalDateTime.class,
                snapshot.path("actionId").asString()));

        long otherSessionId = insertSession(now.plusDays(3));
        mvc.perform(prepareRequest(bearer, "concurrent-prepare", otherSessionId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("重复的准备请求参数不一致"));
    }

    @Test
    void getAndRejectHideActionsFromOtherUsers() throws Exception {
        String ownerBearer = bearer(userId, 0L);
        String actionId = prepare(ownerBearer, "owner-only", sessionId).path("actionId").asString();
        String otherBearer = bearer(otherUserId, 0L);

        mvc.perform(get(PATH + "/{actionId}", actionId).header(HttpHeaders.AUTHORIZATION, otherBearer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("操作记录不存在"));
        mvc.perform(post(PATH + "/{actionId}/reject", actionId).header(HttpHeaders.AUTHORIZATION, otherBearer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("操作记录不存在"));
        assertEquals("PENDING", storedStatus(actionId));

        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(PATH + "/{actionId}/reject", actionId).header(HttpHeaders.AUTHORIZATION, ownerBearer))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("REJECTED"));
        }
        assertEquals("REJECTED", storedStatus(actionId));
    }

    @Test
    void getShowsExpiryWithoutWritingAndRejectCommitsExpiryBeforeReturningConflict() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepare(bearer, "expiry", sessionId).path("actionId").asString();
        jdbc.update("UPDATE agent_action SET expires_at = created_at WHERE id = ?", actionId);
        var before = jdbc.queryForMap("SELECT * FROM agent_action WHERE id = ?", actionId);
        assertEquals("PENDING", before.get("status"));

        mvc.perform(get(PATH + "/{actionId}", actionId).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("EXPIRED"));
        assertEquals(before, jdbc.queryForMap("SELECT * FROM agent_action WHERE id = ?", actionId));

        mvc.perform(post(PATH + "/{actionId}/reject", actionId).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("操作已过期"));
        assertEquals("EXPIRED", storedStatus(actionId));
    }

    @Test
    void passwordChangeInvalidatesOldJwtForAllThreeRoutes() throws Exception {
        String staleBearer = bearer(userId, 0L);
        String actionId = prepare(staleBearer, "before-password-change", sessionId).path("actionId").asString();
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE id = ?",
                passwordEncoder.encode("AgentAction-IT-Changed"), userId);
        long version = jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id = ?", Long.class, userId);
        assertEquals(1L, version);

        mvc.perform(prepareRequest(staleBearer, "after-password-change", sessionId))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        mvc.perform(get(PATH + "/{actionId}", actionId).header(HttpHeaders.AUTHORIZATION, staleBearer))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        mvc.perform(post(PATH + "/{actionId}/reject", actionId).header(HttpHeaders.AUTHORIZATION, staleBearer))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        assertEquals("PENDING", storedStatus(actionId));
        mvc.perform(get(PATH + "/{actionId}", actionId).header(HttpHeaders.AUTHORIZATION, bearer(userId, version)))
                .andExpect(status().isOk());
    }

    @Test
    void hotSessionLookupSeesChangesWithinTheSameSqlSession() throws Exception {
        jdbc.update("INSERT INTO hot_session_control (session_id, phase) VALUES (?, 'PENDING')", sessionId);

        try (var sqlSession = sqlSessionFactory.openSession()) {
            var mapper = sqlSession.getMapper(ActivitySessionMapper.class);
            assertFalse(mapper.isHotSession(sessionId));

            // 直接走 JDBC 修改同一连接上的数据，避免 MyBatis 更新方法顺带清空一级缓存。
            try (var update = sqlSession.getConnection().prepareStatement(
                    "UPDATE hot_session_control SET phase = 'READY' WHERE session_id = ?")) {
                update.setLong(1, sessionId);
                assertEquals(1, update.executeUpdate());
            }
            assertTrue(mapper.isHotSession(sessionId));
            sqlSession.rollback(true);
        }
    }

    @Test
    void confirmCreatesReservationAndReturnsPersistedSnapshotOnRetry() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "ordinary-confirm");

        Instant before = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        JsonNode snapshot = confirm(bearer, actionId);
        Instant after = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        assertPersistedReservation(snapshot, userId);
        Instant confirmedAt = Instant.parse(snapshot.path("confirmedAt").asString());
        assertFalse(confirmedAt.isBefore(before));
        assertFalse(confirmedAt.isAfter(after));
        assertEquals(1, remainingCapacity());
        assertEquals(snapshot, confirm(bearer, actionId));
        assertEquals(1, orderCount());
        assertEquals(1, remainingCapacity());
    }

    @Test
    void eightConcurrentConfirmsReturnOneSucceededSnapshot() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "concurrent-confirm");

        List<JsonNode> snapshots = concurrentConfirms(
                Collections.nCopies(8, bearer), Collections.nCopies(8, actionId));

        JsonNode first = snapshots.getFirst();
        assertPersistedReservation(first, userId);
        for (JsonNode snapshot : snapshots) {
            assertEquals(first, snapshot);
        }
        assertEquals(1, orderCount());
        assertEquals(1, remainingCapacity());
    }

    @Test
    void concurrentConfirmsForLastSeatPersistOneSuccessAndOneFailure() throws Exception {
        jdbc.update("UPDATE activity_session SET capacity = 1, remaining_capacity = 1 WHERE id = ?", sessionId);
        List<Long> users = List.of(userId, otherUserId);
        List<String> bearers = List.of(bearer(userId, 0L), bearer(otherUserId, 0L));
        List<String> actions = List.of(prepareReserve(bearers.get(0), "last-seat"),
                prepareReserve(bearers.get(1), "last-seat"));

        List<JsonNode> snapshots = concurrentConfirms(bearers, actions);

        assertEquals(1L, snapshots.stream().filter(snapshot -> "SUCCEEDED".equals(snapshot.path("status").asString()))
                .count());
        for (int i = 0; i < snapshots.size(); i++) {
            JsonNode snapshot = snapshots.get(i);
            assertEquals(actions.get(i), snapshot.path("actionId").asString());
            if ("SUCCEEDED".equals(snapshot.path("status").asString())) {
                assertPersistedReservation(snapshot, users.get(i));
            } else {
                assertPersistedFailure(snapshot);
                assertEquals(snapshot, confirm(bearers.get(i), actions.get(i)));
            }
        }
        assertEquals(1, orderCount());
        assertEquals(0, remainingCapacity());
    }

    @Test
    void confirmCommitsHotRequestBeforeSubmittingWhenSessionSwitchesToHotMode() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "hot-mode-confirm");
        switchToHotMode();
        when(hotReservationService.submit(eq(sessionId), eq(userId), eq(0L), any(HotCommandRequest.class)))
                .thenAnswer(call -> {
                    HotCommandRequest command = call.getArgument(3);
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals("EXECUTING", storedStatus(actionId));
                    assertEquals(command.requestId(), storedHotRequestId(actionId));
                    assertTrue(HotCommandRequest.validRequestId(command.requestId()));
                    assertNotNull(storedConfirmedAt(actionId));
                    return new HotCommandResponse(command.requestId(), "ACCEPTED", null, null);
                });

        JsonNode snapshot = confirm(bearer, actionId, 202);

        assertEquals(actionId, snapshot.path("actionId").asString());
        assertEquals("EXECUTING", snapshot.path("status").asString());
        assertPersistedConfirmation(snapshot);
        verify(hotReservationService).submit(sessionId, userId, 0L,
                new HotCommandRequest(storedHotRequestId(actionId), Kind.RESERVE, null));
        assertFalse(snapshot.has("hotRequestId"));
        assertEquals(0, orderCount());
        assertEquals(2, remainingCapacity());
    }

    @Test
    void confirmRechecksModeAfterWaitingForSessionLock() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "hot-mode-during-confirm");
        jdbc.update("INSERT INTO hot_session_control (session_id, phase) VALUES (?, 'PENDING')", sessionId);
        acceptHotSubmission();

        try (var executor = Executors.newSingleThreadExecutor()) {
            var confirming = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbc.queryForObject("SELECT id FROM activity_session WHERE id = ? FOR UPDATE", Long.class, sessionId);
                var waiting = executor.submit(() -> confirm(bearer, actionId, 202));
                awaitSessionLockWait();
                jdbc.update("UPDATE hot_session_control SET phase = 'READY' WHERE session_id = ?", sessionId);
                return waiting;
            });
            assertEquals("EXECUTING", confirming.get(10, TimeUnit.SECONDS).path("status").asString());
        }

        verify(hotReservationService).submit(sessionId, userId, 0L,
                new HotCommandRequest(storedHotRequestId(actionId), Kind.RESERVE, null));
        assertEquals(0, orderCount());
        assertEquals(2, remainingCapacity());
    }

    @Test
    void getSettlesTerminalResultBeforeConcurrentConfirmWriteback() throws Exception {
        String bearer = bearer(userId, 0L);
        switchToHotMode();
        String actionId = prepareReserve(bearer, "hot-get-wins");
        var submitting = new CountDownLatch(1);
        var getSettled = new CountDownLatch(1);
        when(hotReservationService.submit(eq(sessionId), eq(userId), eq(0L), any(HotCommandRequest.class)))
                .thenAnswer(call -> {
                    HotCommandRequest command = call.getArgument(3);
                    submitting.countDown();
                    assertTrue(getSettled.await(10, TimeUnit.SECONDS));
                    return new HotCommandResponse(command.requestId(), "ACCEPTED", null, null);
                });
        when(hotReservationService.query(eq(sessionId), eq(userId), any(String.class)))
                .thenAnswer(call -> {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    return new HotCommandResponse(call.getArgument(2), "SUCCEEDED", 123L, null);
                });

        JsonNode settled;
        try (var executor = Executors.newSingleThreadExecutor()) {
            var confirming = executor.submit(() -> confirm(bearer, actionId));
            try {
                assertTrue(submitting.await(10, TimeUnit.SECONDS));
                settled = readAction(bearer, actionId);
                assertEquals("SUCCEEDED", settled.path("status").asString());
                assertEquals(123L, settled.path("result").path("reservationOrderId").asLong());
                assertPersistedConfirmation(settled);
            } finally {
                getSettled.countDown();
            }
            assertEquals(settled, confirming.get(10, TimeUnit.SECONDS));
        }
        assertEquals(settled, readAction(bearer, actionId));
        verify(hotReservationService).query(sessionId, userId, storedHotRequestId(actionId));
    }

    @Test
    void getExposesUnknownAfterInterruptionAndConfirmRetriesSavedRequestAfterExpiry() throws Exception {
        String bearer = bearer(userId, 0L);
        switchToHotMode();
        String actionId = prepareReserve(bearer, "hot-confirm-interrupted");
        var interruption = new AssertionError("模拟提交前进程中断");
        when(hotReservationService.submit(eq(sessionId), eq(userId), eq(0L), any(HotCommandRequest.class)))
                .thenThrow(interruption)
                .thenAnswer(call -> {
                    HotCommandRequest command = call.getArgument(3);
                    return new HotCommandResponse(command.requestId(), "ACCEPTED", null, null);
                });

        mvc.perform(confirmRequest(bearer, actionId))
                .andExpect(status().isInternalServerError())
                .andExpect(result -> assertEquals(interruption, result.getResolvedException().getCause()));
        assertEquals("EXECUTING", storedStatus(actionId));
        String requestId = storedHotRequestId(actionId);
        assertTrue(HotCommandRequest.validRequestId(requestId));
        var confirmedAt = storedConfirmedAt(actionId);

        when(hotReservationService.query(sessionId, userId, requestId))
                .thenReturn(new HotCommandResponse(requestId, "UNKNOWN", null, null));
        var committed = jdbc.queryForMap("SELECT * FROM agent_action WHERE id = ?", actionId);
        assertEquals("UNKNOWN", readAction(bearer, actionId).path("status").asString());
        assertEquals(committed, jdbc.queryForMap("SELECT * FROM agent_action WHERE id = ?", actionId));
        verify(hotReservationService).submit(sessionId, userId, 0L,
                new HotCommandRequest(requestId, Kind.RESERVE, null));

        jdbc.update("UPDATE agent_action SET expires_at = created_at WHERE id = ?", actionId);
        assertEquals("EXECUTING", confirm(bearer, actionId, 202).path("status").asString());
        assertEquals(requestId, storedHotRequestId(actionId));
        assertEquals(confirmedAt, storedConfirmedAt(actionId));
        verify(hotReservationService, times(2)).submit(sessionId, userId, 0L,
                new HotCommandRequest(requestId, Kind.RESERVE, null));
    }

    @Test
    void staleJwtCannotConfirmPendingExpiredMissingOrOtherUsersActions() throws Exception {
        String staleBearer = bearer(userId, 0L);
        String pending = prepareReserve(staleBearer, "stale-pending-confirm");
        String expired = prepareReserve(staleBearer, "stale-expired-confirm");
        String other = prepareReserve(bearer(otherUserId, 0L), "stale-other-confirm");
        jdbc.update("UPDATE agent_action SET expires_at = created_at WHERE id = ?", expired);
        changePassword();

        for (String actionId : List.of(pending, expired, UUID.randomUUID().toString(), other)) {
            assertUnauthorizedConfirm(staleBearer, actionId);
        }

        for (String actionId : List.of(pending, expired, other)) {
            assertEquals("PENDING", storedStatus(actionId));
            assertNull(storedConfirmedAt(actionId));
        }
        assertEquals(0, orderCount());
        assertEquals(2, remainingCapacity());
    }

    @Test
    void staleJwtCannotReadSucceededSnapshot() throws Exception {
        String staleBearer = bearer(userId, 0L);
        String actionId = prepareReserve(staleBearer, "stale-succeeded-confirm");
        JsonNode original = confirm(staleBearer, actionId);
        assertEquals("SUCCEEDED", original.path("status").asString());
        changePassword();

        assertUnauthorizedConfirm(staleBearer, actionId);

        assertEquals(original, confirm(bearer(userId, 1L), actionId));
        assertEquals(1, orderCount());
    }

    @Test
    void staleJwtCannotStartHotReservationWhenSessionSwitchesToHotMode() throws Exception {
        String staleBearer = bearer(userId, 0L);
        String actionId = prepareReserve(staleBearer, "stale-hot-confirm");
        switchToHotMode();
        changePassword();

        assertUnauthorizedConfirm(staleBearer, actionId);

        assertEquals("PENDING", storedStatus(actionId));
        assertNull(storedConfirmedAt(actionId));
        assertNull(storedHotRequestId(actionId));
        verifyNoInteractions(hotReservationService);
        assertEquals(0, orderCount());
        assertEquals(2, remainingCapacity());
    }

    @Test
    void confirmHidesOtherUsersAction() throws Exception {
        String actionId = prepareReserve(bearer(userId, 0L), "confirm-owner-only");

        mvc.perform(confirmRequest(bearer(otherUserId, 0L), actionId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("操作记录不存在"));

        assertEquals("PENDING", storedStatus(actionId));
        assertEquals(0, orderCount());
    }

    @Test
    void confirmCommitsExpiryBeforeReturningConflict() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "confirm-expiry");
        jdbc.update("UPDATE agent_action SET expires_at = created_at WHERE id = ?", actionId);

        mvc.perform(confirmRequest(bearer, actionId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("操作已过期"));

        assertEquals("EXPIRED", storedStatus(actionId));
        assertNull(storedConfirmedAt(actionId));
        assertEquals(0, orderCount());
    }

    @Test
    void confirmReturnsConflictForRejectedAction() throws Exception {
        String bearer = bearer(userId, 0L);
        String actionId = prepareReserve(bearer, "rejected-confirm");
        mvc.perform(post(PATH + "/{actionId}/reject", actionId).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());

        mvc.perform(confirmRequest(bearer, actionId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("当前操作状态不允许确认"));

        assertEquals("REJECTED", storedStatus(actionId));
        assertNull(storedConfirmedAt(actionId));
        assertEquals(0, orderCount());
    }

    @Test
    void confirmCreatesWaitlistEntryAndReturnsPersistedSnapshotOnRetry() throws Exception {
        jdbc.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
        String bearer = bearer(userId, 0L);
        String actionId = prepareWaitlist(bearer, "join-waitlist-confirm");

        JsonNode snapshot = confirm(bearer, actionId);

        assertPersistedWaitlist(snapshot);
        assertEquals(snapshot, confirm(bearer, actionId));
        assertEquals(1, waitlistCount());
        assertEquals(0, orderCount());
    }

    @Test
    void eightConcurrentWaitlistConfirmsReturnOneSucceededSnapshot() throws Exception {
        jdbc.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
        String bearer = bearer(userId, 0L);
        String actionId = prepareWaitlist(bearer, "concurrent-waitlist-confirm");

        List<JsonNode> snapshots = concurrentConfirms(Collections.nCopies(8, bearer), Collections.nCopies(8, actionId));

        JsonNode first = snapshots.getFirst();
        assertPersistedWaitlist(first);
        for (JsonNode snapshot : snapshots) {
            assertEquals(first, snapshot);
        }
        assertEquals(1, waitlistCount());
        assertEquals(0, orderCount());
    }

    @Test
    void failedReserveRequiresAnExplicitNewWaitlistAction() throws Exception {
        jdbc.update("UPDATE activity_session SET capacity = 1, remaining_capacity = 1 WHERE id = ?", sessionId);
        String bearer = bearer(userId, 0L);
        String otherBearer = bearer(otherUserId, 0L);
        String reserve = prepareReserve(bearer, "reserve-before-last-seat-taken");
        String otherReserve = prepareReserve(otherBearer, "take-last-seat");
        assertPersistedReservation(confirm(otherBearer, otherReserve), otherUserId);
        assertEquals(0, remainingCapacity());

        JsonNode failed = confirm(bearer, reserve);

        assertEquals("RESERVE", failed.path("actionType").asString());
        assertPersistedFailure(failed);
        assertEquals(0, waitlistCount());
        assertEquals(1, orderCount());

        String waitlist = prepareWaitlist(bearer, "explicit-waitlist-after-reserve-failed");
        assertPersistedWaitlist(confirm(bearer, waitlist));
        assertEquals(1, waitlistCount());
        assertEquals(1, orderCount());
        assertEquals(failed, confirm(bearer, reserve));
    }

    @Test
    void waitlistConfirmFailsWithoutReservingWhenASeatBecomesAvailable() throws Exception {
        jdbc.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
        String bearer = bearer(userId, 0L);
        String actionId = prepareWaitlist(bearer, "waitlist-before-seat-freed");
        jdbc.update("UPDATE activity_session SET remaining_capacity = 1 WHERE id = ?", sessionId);

        JsonNode snapshot = confirm(bearer, actionId);

        assertEquals("JOIN_WAITLIST", snapshot.path("actionType").asString());
        assertPersistedFailure(snapshot);
        assertTrue(snapshot.path("error").path("message").asString().contains("请直接预约"));
        assertEquals(0, orderCount());
        assertEquals(0, waitlistCount());
    }

    @Test
    void waitlistConfirmSubmitsJoinWhenSessionSwitchesToHotMode() throws Exception {
        jdbc.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
        String bearer = bearer(userId, 0L);
        String actionId = prepareWaitlist(bearer, "hot-mode-waitlist-confirm");
        switchToHotMode();
        acceptHotSubmission();

        JsonNode snapshot = confirm(bearer, actionId, 202);

        assertEquals("EXECUTING", snapshot.path("status").asString());
        assertPersistedConfirmation(snapshot);
        verify(hotReservationService).submit(sessionId, userId, 0L,
                new HotCommandRequest(storedHotRequestId(actionId), Kind.JOIN_WAITLIST, null));
        assertEquals(0, waitlistCount());
        assertEquals(0, orderCount());
    }

    @Test
    void staleJwtCannotStartHotWaitlistJoinWhenSessionSwitchesToHotMode() throws Exception {
        jdbc.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
        String staleBearer = bearer(userId, 0L);
        String actionId = prepareWaitlist(staleBearer, "stale-hot-waitlist-confirm");
        switchToHotMode();
        changePassword();

        assertUnauthorizedConfirm(staleBearer, actionId);

        assertEquals("PENDING", storedStatus(actionId));
        assertNull(storedConfirmedAt(actionId));
        assertNull(storedHotRequestId(actionId));
        verifyNoInteractions(hotReservationService);
        assertEquals(0, waitlistCount());
        assertEquals(0, orderCount());
    }

    @Test
    void confirmCancelsReservationAfterCheckingAccountVersion() throws Exception {
        String bearer = bearer(userId, 0L);
        String reserveActionId = prepareReserve(bearer, "it-reserve-before-cancel");
        JsonNode reserveSnapshot = confirm(bearer, reserveActionId);
        long reservationId = reserveSnapshot.path("result").path("reservationOrderId").asLong();

        var cancelReq = post(PATH)
                .header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "prepareRequestId", "it-cancel-reservation",
                        "actionType", "CANCEL_RESERVATION",
                        "sessionId", sessionId,
                        "targetId", reservationId
                )));
        var cancelResp = mvc.perform(cancelReq)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actionType").value("CANCEL_RESERVATION"))
                .andExpect(jsonPath("$.data.targetId").value(reservationId))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andReturn().getResponse();
        String cancelActionId = json.readTree(cancelResp.getContentAsByteArray()).path("data").path("actionId").asString();

        mvc.perform(confirmRequest(bearer, cancelActionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.result.reservationOrderId").value(reservationId));
        assertEquals("SUCCEEDED", storedStatus(cancelActionId));
        assertEquals(2, jdbc.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId));
    }

    private long insertUser(String name, String passwordHash) {
        return insert("INSERT INTO app_user (email, password_hash, display_name) VALUES (?, ?, ?)",
                name + "@example.com", passwordHash, name);
    }

    private long insertSession(LocalDateTime startsAt) {
        return insert("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time, booking_end_time, capacity, remaining_capacity)
                VALUES (?, ?, ?, ?, ?, 2, 2)
                """, activityId, startsAt, startsAt.plusHours(2), now.minusHours(1), now.plusHours(1));
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    private String bearer(long id, long authVersion) {
        return "Bearer " + issuer.issueAccessToken(id, SystemRole.USER, authVersion).getTokenValue();
    }

    private JsonNode prepare(String bearer, String requestId, long id) throws Exception {
        var response = mvc.perform(prepareRequest(bearer, requestId, id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private MockHttpServletRequestBuilder prepareRequest(String bearer, String requestId, long id) {
        return prepareRequest(bearer, requestId, id, "RESERVE");
    }

    private MockHttpServletRequestBuilder prepareRequest(String bearer, String requestId, long id, String actionType) {
        return post(PATH).header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "prepareRequestId", requestId, "actionType", actionType, "sessionId", id)));
    }

    private String prepareReserve(String bearer, String requestId) throws Exception {
        return prepare(bearer, requestId, sessionId).path("actionId").asString();
    }

    private String prepareWaitlist(String bearer, String requestId) throws Exception {
        var response = mvc.perform(prepareRequest(bearer, requestId, sessionId, "JOIN_WAITLIST"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("actionId").asString();
    }

    private MockHttpServletRequestBuilder confirmRequest(String bearer, String actionId) {
        return post(PATH + "/{actionId}/confirm", actionId).header(HttpHeaders.AUTHORIZATION, bearer);
    }

    private JsonNode confirm(String bearer, String actionId) throws Exception {
        return confirm(bearer, actionId, 200);
    }

    private JsonNode confirm(String bearer, String actionId, int httpStatus) throws Exception {
        var response = mvc.perform(confirmRequest(bearer, actionId))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private JsonNode readAction(String bearer, String actionId) throws Exception {
        var response = mvc.perform(get(PATH + "/{actionId}", actionId).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private List<JsonNode> concurrentConfirms(List<String> bearers, List<String> actionIds) throws Exception {
        int requests = actionIds.size();
        var start = new CyclicBarrier(requests);
        List<Callable<JsonNode>> tasks = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            String bearer = bearers.get(i);
            String actionId = actionIds.get(i);
            tasks.add(() -> {
                start.await(10, TimeUnit.SECONDS);
                return confirm(bearer, actionId);
            });
        }

        try (var executor = Executors.newFixedThreadPool(requests)) {
            var responses = executor.invokeAll(tasks, 20, TimeUnit.SECONDS);
            List<JsonNode> snapshots = new ArrayList<>();
            for (var response : responses) {
                snapshots.add(response.get());
            }
            return snapshots;
        }
    }

    private void assertUnauthorizedConfirm(String bearer, String actionId) throws Exception {
        mvc.perform(confirmRequest(bearer, actionId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    private void assertPersistedReservation(JsonNode snapshot, long ownerId) {
        assertEquals("SUCCEEDED", snapshot.path("status").asString());
        assertPersistedConfirmation(snapshot);
        long orderId = snapshot.path("result").path("reservationOrderId").asLong();
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM reservation_order
                WHERE id = ? AND session_id = ? AND user_id = ? AND status = 'CONFIRMED'
                """, Integer.class, orderId, sessionId, ownerId));
    }

    private void assertPersistedWaitlist(JsonNode snapshot) {
        assertEquals("JOIN_WAITLIST", snapshot.path("actionType").asString());
        assertEquals("SUCCEEDED", snapshot.path("status").asString());
        assertPersistedConfirmation(snapshot);
        JsonNode result = snapshot.path("result");
        assertTrue(result.path("reservationOrderId").isNull());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM waitlist_entry
                WHERE id = ? AND session_id = ? AND user_id = ? AND status = 'WAITING'
                """, Integer.class, result.path("waitlistEntryId").asLong(), sessionId, userId));
    }

    private void assertPersistedFailure(JsonNode snapshot) {
        assertEquals("FAILED", snapshot.path("status").asString());
        assertEquals("CONFLICT", snapshot.path("error").path("code").asString());
        assertPersistedConfirmation(snapshot);
        var stored = jdbc.queryForMap("SELECT result_json, error_code, error_message FROM agent_action WHERE id = ?",
                snapshot.path("actionId").asString());
        assertNull(stored.get("result_json"));
        assertEquals("CONFLICT", stored.get("error_code"));
        assertEquals(snapshot.path("error").path("message").asString(), stored.get("error_message"));
    }

    private void assertPersistedConfirmation(JsonNode snapshot) {
        String actionId = snapshot.path("actionId").asString();
        assertEquals(snapshot.path("status").asString(), storedStatus(actionId));
        Instant confirmedAt = Instant.parse(snapshot.path("confirmedAt").asString());
        assertEquals(LocalDateTime.ofInstant(confirmedAt, ZoneOffset.UTC), storedConfirmedAt(actionId));
    }

    private LocalDateTime storedConfirmedAt(String actionId) {
        return jdbc.queryForObject("SELECT confirmed_at FROM agent_action WHERE id = ?", LocalDateTime.class, actionId);
    }

    private String storedHotRequestId(String actionId) {
        return jdbc.queryForObject("SELECT hot_request_id FROM agent_action WHERE id = ?", String.class, actionId);
    }

    private int orderCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM reservation_order WHERE session_id = ?", Integer.class, sessionId);
    }

    private int waitlistCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM waitlist_entry WHERE session_id = ?", Integer.class, sessionId);
    }

    private int remainingCapacity() {
        return jdbc.queryForObject("SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId);
    }

    private void changePassword() {
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE id = ?",
                passwordEncoder.encode("AgentAction-IT-Changed"), userId);
        assertEquals(1L, jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id = ?", Long.class, userId));
    }

    private void switchToHotMode() {
        jdbc.update("INSERT INTO hot_session_control (session_id, phase) VALUES (?, 'READY')", sessionId);
    }

    private void acceptHotSubmission() {
        when(hotReservationService.submit(eq(sessionId), eq(userId), eq(0L), any(HotCommandRequest.class)))
                .thenAnswer(call -> new HotCommandResponse(
                        call.<HotCommandRequest>getArgument(3).requestId(), "ACCEPTED", null, null));
    }

    private void awaitSessionLockWait() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.threads t ON t.thread_id = w.blocking_thread_id
                        WHERE t.processlist_id = CONNECTION_ID()
                    )
                    """, Boolean.class))) {
                return;
            }
            assertDoesNotThrow(() -> Thread.sleep(10));
        }
        throw new AssertionError("确认请求未等待场次锁");
    }

    private String storedStatus(String actionId) {
        return jdbc.queryForObject("SELECT status FROM agent_action WHERE id = ?", String.class, actionId);
    }

    private static String newJwtSecret() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    static class IsolatedSchemaInitializer implements ApplicationContextInitializer<GenericApplicationContext> {
        @Override
        public void initialize(GenericApplicationContext context) {
            var environment = context.getEnvironment();
            URI configuredUrl = URI.create(environment.getRequiredProperty("spring.datasource.url").substring(5));
            String serverUrl = "jdbc:mysql://" + configuredUrl.getRawAuthority() + "/";
            String options = configuredUrl.getRawQuery() == null ? "" : "?" + configuredUrl.getRawQuery();
            String username = environment.getRequiredProperty("spring.datasource.username");
            String password = environment.getRequiredProperty("spring.datasource.password");
            String schema = SCHEMA_PREFIX + UUID.randomUUID().toString().replace("-", "");
            String isolatedUrl = serverUrl + schema + options;

            var admin = new JdbcTemplate(new DriverManagerDataSource(serverUrl + options, username, password));
            admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            String dropSchema = "DROP DATABASE `" + schema + "`";
            try {
                var populator = new ResourceDatabasePopulator(new ClassPathResource("db/mysql/schema.sql"));
                populator.setCommentPrefixes("--", "#");
                populator.setSqlScriptEncoding("UTF-8");
                populator.execute(new DriverManagerDataSource(isolatedUrl, username, password));
            } catch (RuntimeException exception) {
                admin.execute(dropSchema);
                throw exception;
            }
            context.getDefaultListableBeanFactory().registerDisposableBean(schema, () -> admin.execute(dropSchema));
            TestPropertyValues.of("spring.datasource.url=" + isolatedUrl, "spring.datasource.hikari.jdbc-url=" + isolatedUrl)
                    .applyTo(context);
        }
    }
}
