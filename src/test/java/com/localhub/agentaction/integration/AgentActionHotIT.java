package com.localhub.agentaction.integration;

import com.localhub.agentaction.domain.AgentActionType;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.hotreservation.domain.HotCommand.Kind;
import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.domain.HotSessionPhase;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.exception.HotAdmissionRejectedException;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotSessionLifecycleService;
import com.localhub.hotreservation.service.HotSessionMaintenanceService;
import com.localhub.hotreservation.service.impl.HotSessionStateCacheImpl;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.localhub.agentaction.domain.AgentActionType.*;
import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "localhub.benchmark.schema", matches = "localhub_bench_[0-9a-f]{12}")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "localhub.hot-reservation.enabled=true",
        "localhub.hot-reservation.initial-delay-ms=3600000",
        "localhub.hot-reservation.stream-host=127.0.0.1",
        "localhub.hot-reservation.stream-port=15552",
        "localhub.hot-reservation.stream-nodes=127.0.0.1:15552,127.0.0.1:15553,127.0.0.1:15554",
        "localhub.hot-reservation.replicas=3",
        "spring.rabbitmq.username=hot_test",
        "spring.rabbitmq.password=localhub-hot-it-only",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.activity.detail-warmup.enabled=false",
        "spring.data.redis.cluster.nodes=127.0.0.1:7401,127.0.0.1:7402,127.0.0.1:7403"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AgentActionHotIT {
    private static final String PATH = "/api/agent-actions";
    private static final String SCHEMA = System.getProperty("localhub.benchmark.schema");
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:3306/" + SCHEMA);
        registry.add("localhub.hot-reservation.stream-prefix", () -> SCHEMA + ".agent-action.hot.");
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    @Autowired JsonMapper json;
    @Autowired JwtTokenIssuer jwtIssuer;
    @Autowired HotSessionLifecycleService lifecycle;
    @Autowired HotSessionMaintenanceService maintenance;
    @Autowired HotReservationMapper hotMapper;
    @Autowired HotAdmissionCache admission;
    @Autowired HotCommandLog stream;
    @Autowired StringRedisTemplate redis;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void allFourActionsSettleAndReplayWithTheSameBusinessIds() throws Exception {
        long session = session(1);
        activate(session);
        long booker = user();
        long waiter = user();

        long order = completeHot(booker, session, RESERVE, Kind.RESERVE, null, "CONFIRMED");
        long entry = completeHot(waiter, session, JOIN_WAITLIST, Kind.JOIN_WAITLIST, null, "WAITING");
        assertEquals(entry, completeHot(waiter, session, CANCEL_WAITLIST, Kind.LEAVE_WAITLIST, entry, "CANCELLED"));
        assertEquals(order,
                completeHot(booker, session, CANCEL_RESERVATION, Kind.CANCEL_RESERVATION, order, "CANCELLED"));

        assertEquals(1, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", session));
        assertEquals(1, count("SELECT COUNT(*) FROM waitlist_entry WHERE session_id=?", session));
        assertEquals(4, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", session));
        assertRedisCapacity(session, "1");
    }

    @Test
    void fullAdmissionCanBeRetriedWithTheSameRequestIdAfterCancellation() throws Exception {
        long session = session(1);
        activate(session);
        long booker = user();
        long retryingUser = user();
        long order = completeHot(booker, session, RESERVE, Kind.RESERVE, null, "CONFIRMED");
        assertRedisCapacity(session, "0");

        String action = prepare(retryingUser, session, RESERVE, null, true);
        String requestId = confirmWhileFull(retryingUser, session, action);
        // HTTP 只返回 UNKNOWN，直接向真实 Lua 核对同一申请未受理的原因。
        var rejection = assertThrows(HotAdmissionRejectedException.class, () -> admission.admit(
                session, retryingUser, 0, new HotCommandRequest(requestId, Kind.RESERVE, null),
                true, hotMapper.selectState(session).generation()));
        assertTrue(rejection.getMessage().endsWith("FULL"), rejection::getMessage);

        completeHot(booker, session, CANCEL_RESERVATION, Kind.CANCEL_RESERVATION, order, "CANCELLED");
        assertRedisCapacity(session, "1");

        assertEquals(requestId, confirmAdmitted(retryingUser, action));
        settleAndReplay(retryingUser, session, action, requestId, Kind.RESERVE, null, "CONFIRMED");
        assertRedisCapacity(session, "0");
        assertEquals(2, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", session));
        assertEquals(3, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", session));
    }

    @Test
    void passwordChangeAfterAdmissionProducesDurableFailureAndGetSettlesIt() throws Exception {
        long session = session(1);
        activate(session);
        long user = user();
        String action = prepare(user, session, RESERVE, null, true);

        // 场次行锁只挡住消费事务，HTTP 可以完成真实准入和发布确认。
        String requestId = new TransactionTemplate(transactions).execute(transaction -> {
            jdbc.queryForObject("SELECT id FROM activity_session WHERE id=? FOR UPDATE", Long.class, session);
            assertStatus(confirm(user, 0, action), 202, "EXECUTING");
            String admittedId = storedRequestId(action);
            assertNotNull(admittedId);
            var command = admission.command(session, admittedId);
            assertNotNull(command);
            assertEquals(0L, command.authVersion());
            assertTrue(admission.accepted(session, admittedId));
            assertNull(hotMapper.selectResult(session, admittedId));
            changePassword(user);
            return admittedId;
        });

        var deadline = System.nanoTime() + TIMEOUT.toNanos();
        HotResult failed = hotMapper.selectResult(session, requestId);
        while (failed == null && System.nanoTime() < deadline) {
            Thread.sleep(50);
            failed = hotMapper.selectResult(session, requestId);
        }
        assertNotNull(failed, "未收到密码变更后的消费结果");
        assertEquals("FAILED", failed.status());
        assertEquals("RESERVE", failed.commandType());
        assertEquals(user, failed.userId());
        assertTrue(failed.streamOffset() >= 0);
        assertTrue(failed.reason().contains("账号状态已变化"), failed::reason);
        assertNull(failed.businessId());
        assertEquals("EXECUTING", storedStatus(action));

        JsonNode settled = awaitTerminal(user, 1, action, "FAILED");
        JsonNode error = settled.path("error");
        assertEquals("CONFLICT", error.path("code").asString());
        assertEquals(failed.reason(), error.path("message").asString());
        assertEquals(Map.of("error_code", "CONFLICT", "error_message", failed.reason()),
                jdbc.queryForMap("SELECT error_code, error_message FROM agent_action WHERE id=?", action));
        assertEquals("FAILED", storedStatus(action));
        assertEquals(requestId, storedRequestId(action));
        assertNull(jdbc.queryForObject("SELECT result_json FROM agent_action WHERE id=?", String.class, action));
        assertEquals(0, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", session));
    }

    @Test
    void passwordChangeBeforeConfirmOrRetryReturnsUnauthorizedWithoutSubmitting() throws Exception {
        long session = session(1);
        activate(session);
        long booker = user();
        long retryingUser = user();
        long pendingUser = user();
        long order = completeHot(booker, session, RESERVE, Kind.RESERVE, null, "CONFIRMED");
        String retrying = prepare(retryingUser, session, RESERVE, null, true);
        String requestId = confirmWhileFull(retryingUser, session, retrying);
        String pending = prepare(pendingUser, session, RESERVE, null, true);

        completeHot(booker, session, CANCEL_RESERVATION, Kind.CANCEL_RESERVATION, order, "CANCELLED");
        assertRedisCapacity(session, "1");
        var before = stream.diagnostics(session);
        assertEquals("AVAILABLE", before.statsStatus());
        assertNotNull(before.committedOffset());
        changePassword(pendingUser);
        changePassword(retryingUser);

        assertUnauthorized(confirm(pendingUser, 0, pending));
        assertUnauthorized(confirm(retryingUser, 0, retrying));

        assertEquals("PENDING", storedStatus(pending));
        assertNull(storedRequestId(pending));
        assertEquals("UNKNOWN", storedStatus(retrying));
        assertEquals(requestId, storedRequestId(retrying));
        assertNull(admission.command(session, requestId));
        assertFalse(admission.accepted(session, requestId));
        assertRedisCapacity(session, "1");
        var after = stream.diagnostics(session);
        assertEquals("AVAILABLE", after.statsStatus());
        assertEquals(before.committedOffset(), after.committedOffset());
        assertEquals(2, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", session));
        assertEquals(0, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND status='CONFIRMED'", session));
    }

    @Test
    void normalPreparationRoutesToHotInfrastructureWhenActivatedBeforeConfirm() throws Exception {
        long session = session(1);
        long user = user();
        assertNull(hotMapper.selectState(session));
        String action = prepare(user, session, RESERVE, null, false);
        assertNull(storedRequestId(action));

        activate(session);
        assertStatus(confirm(user, 0, action), 202, "EXECUTING");
        String requestId = storedRequestId(action);
        assertNotNull(requestId);
        assertEquals("EXECUTING", storedStatus(action));
        settleAndReplay(user, session, action, requestId, Kind.RESERVE, null, "CONFIRMED");
        assertRedisCapacity(session, "0");
    }

    private long completeHot(long user, long session, AgentActionType type, Kind kind, Long target, String status)
            throws Exception {
        String action = prepare(user, session, type, target, true);
        return settleAndReplay(user, session, action, confirmAdmitted(user, action), kind, target, status);
    }

    private long settleAndReplay(long user, long session, String action, String requestId, Kind kind, Long target,
                                 String businessStatus) throws Exception {
        JsonNode result = awaitTerminal(user, 0, action, "SUCCEEDED").path("result");
        boolean reservation = kind == Kind.RESERVE || kind == Kind.CANCEL_RESERVATION;
        String idField = reservation ? "reservationOrderId" : "waitlistEntryId";
        long businessId = result.path(idField).asLong();
        assertTrue(businessId > 0, result::toString);
        if (target != null) {
            assertEquals(target.longValue(), businessId);
        }
        assertTrue(result.path(reservation ? "waitlistEntryId" : "reservationOrderId").isNull());
        assertEquals("SUCCEEDED", storedStatus(action));
        assertEquals(requestId, storedRequestId(action));
        assertEquals(result,
                json.readTree(jdbc.queryForObject("SELECT result_json FROM agent_action WHERE id=?", String.class, action)));

        HotResult durable = hotMapper.selectResult(session, requestId);
        assertNotNull(durable);
        assertEquals("SUCCEEDED", durable.status());
        assertEquals(kind.name(), durable.commandType());
        assertEquals(user, durable.userId());
        assertEquals(target, durable.targetId());
        assertEquals(businessId, durable.businessId());
        assertTrue(durable.streamOffset() >= 0);

        String table = reservation ? "reservation_order" : "waitlist_entry";
        String businessRows = "SELECT id, status FROM " + table + " WHERE session_id=? AND user_id=?";
        var expected = List.of(Map.of("id", businessId, "status", businessStatus));
        assertEquals(expected, jdbc.queryForList(businessRows, session, user));
        int resultCount = count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", session);
        assertEquals(result, assertStatus(confirm(user, 0, action), 200, "SUCCEEDED").path("result"));
        assertEquals(requestId, storedRequestId(action));
        assertEquals(expected, jdbc.queryForList(businessRows, session, user));
        assertEquals(resultCount, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", session));
        maintenance.tick();
        return businessId;
    }

    private String confirmWhileFull(long user, long session, String action) {
        assertStatus(confirm(user, 0, action), 202, "UNKNOWN");
        String requestId = storedRequestId(action);
        assertNotNull(requestId);
        assertEquals("UNKNOWN", storedStatus(action));
        assertNull(admission.command(session, requestId));
        assertFalse(admission.accepted(session, requestId));
        assertNull(hotMapper.selectResult(session, requestId));
        assertEquals(0, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND user_id=?", session, user));
        return requestId;
    }

    private String confirmAdmitted(long user, String action) {
        var response = confirm(user, 0, action);
        if (response.statusCode() == 202) {
            assertStatus(response, 202, "EXECUTING");
        } else {
            assertStatus(response, 200, "SUCCEEDED");
        }
        String requestId = storedRequestId(action);
        assertNotNull(requestId);
        return requestId;
    }

    private JsonNode awaitTerminal(long user, long version, String action, String status) throws InterruptedException {
        var deadline = System.nanoTime() + TIMEOUT.toNanos();
        JsonNode snapshot;
        do {
            var response = send(user, version, PATH + "/" + action, false, null);
            assertEquals(200, response.statusCode(), response::body);
            snapshot = json.readTree(response.body()).path("data");
            String actual = snapshot.path("status").asString();
            if (!actual.equals("UNKNOWN") && !actual.equals("EXECUTING")) {
                assertEquals(status, actual, snapshot::toString);
                assertEquals(action, snapshot.path("actionId").asString());
                return snapshot;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        return fail("等待 " + action + " 进入 " + status + " 超时，最后一次响应为 " + snapshot);
    }

    private String prepare(long user, long session, AgentActionType type, Long target, boolean hot) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("actionType", type.name());
        payload.put("sessionId", session);
        payload.put("prepareRequestId", UUID.randomUUID().toString());
        if (target != null) {
            payload.put("targetId", target);
        }
        JsonNode data = assertStatus(send(user, 0, PATH, true, payload), 200, "PENDING");
        assertEquals(type.name(), data.path("actionType").asString());
        assertEquals(session, data.path("sessionId").asLong());
        String summary = data.path("card").path("summary").asString();
        assertTrue(summary.startsWith(switch (type) {
            case RESERVE -> "准备预约";
            case JOIN_WAITLIST -> "准备加入候补";
            case CANCEL_RESERVATION -> "准备取消预约";
            case CANCEL_WAITLIST -> "准备取消候补排队";
        }), () -> summary);
        assertEquals(hot, summary.contains("结果可能需要稍等片刻"), () -> summary);
        assertFalse(summary.toLowerCase(Locale.ROOT).matches(".*(redis|lua|rabbitmq|stream|热点|异步|准入).*"),
                () -> summary);
        return UUID.fromString(data.path("actionId").asString()).toString();
    }

    private HttpResponse<String> confirm(long user, long version, String action) {
        return send(user, version, PATH + "/" + action + "/confirm", true, null);
    }

    private HttpResponse<String> send(long user, long version, String path, boolean post, Map<String, ?> payload) {
        var token = jwtIssuer.issueAccessToken(user, SystemRole.USER, version).getTokenValue();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + token);
        if (post) {
            if (payload == null) {
                request.POST(HttpRequest.BodyPublishers.noBody());
            } else {
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)));
            }
        } else {
            request.GET();
        }
        return assertDoesNotThrow(() -> HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString()));
    }

    private JsonNode assertStatus(HttpResponse<String> response, int httpStatus, String status) {
        assertEquals(httpStatus, response.statusCode(), response::body);
        JsonNode body = json.readTree(response.body());
        assertEquals(200, body.path("code").asInt(), response::body);
        JsonNode data = body.path("data");
        assertEquals(status, data.path("status").asString(), response::body);
        return data;
    }

    private void assertUnauthorized(HttpResponse<String> response) {
        assertEquals(401, response.statusCode(), response::body);
        assertEquals(401, json.readTree(response.body()).path("code").asInt(), response::body);
    }

    private void activate(long session) {
        lifecycle.warmup(session);
        assertEquals(HotSessionPhase.READY, hotMapper.selectState(session).phase());
    }

    private void assertRedisCapacity(long session, String remaining) {
        String key = HotSessionStateCacheImpl.stateKey(session);
        assertEquals(remaining, redis.opsForHash().get(key, "dbRemaining"));
        assertEquals("0", redis.opsForHash().get(key, "pendingCount"));
    }

    private String storedRequestId(String action) {
        return jdbc.queryForObject("SELECT hot_request_id FROM agent_action WHERE id=?", String.class, action);
    }

    private String storedStatus(String action) {
        return jdbc.queryForObject("SELECT status FROM agent_action WHERE id=?", String.class, action);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private long user() {
        String name = "hot-agent-" + UUID.randomUUID();
        return insert("INSERT INTO app_user (email, password_hash, display_name) VALUES (?, ?, ?)",
                name + "@example.com", "before-change", name);
    }

    private void changePassword(long user) {
        assertEquals(1, jdbc.update("UPDATE app_user SET password_hash=? WHERE id=?", "after-change", user));
        assertEquals(1L, jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, user));
    }

    private long session(int capacity) {
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        LocalDateTime now = LocalDateTime.now(clock);
        return insert("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time, booking_end_time,
                     capacity, remaining_capacity, status)
                VALUES (1606, ?, ?, ?, ?, ?, ?, 'SCHEDULED')
                """, now.plusHours(2), now.plusHours(3), now.minusHours(1), now.plusHours(1), capacity, capacity);
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < args.length; index++) {
                statement.setObject(index + 1, args[index]);
            }
            return statement;
        }, key);
        return key.getKey().longValue();
    }
}
