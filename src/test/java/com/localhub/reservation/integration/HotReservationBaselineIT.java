package com.localhub.reservation.integration;

import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.user.domain.SystemRole;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 对隔离的种子库执行真实 HTTP 预约和候补基线。 */
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "localhub.benchmark.schema", matches = "localhub_bench_[0-9a-f]{12}")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.waitlist.capacity-events.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false"
})
class HotReservationBaselineIT {
    private static final long HOT = 5371;
    private static final long FULL = 5375;
    private static final int USERS = 500;
    private static final int CLIENTS = 64;
    private static final String SCHEMA = System.getProperty("localhub.benchmark.schema");
    private static final String JWT_SECRET = Base64.getEncoder().encodeToString(SecureRandom.getSeed(32));
    private static final String LOCK_WAITS_SQL = """
            SELECT l.OBJECT_NAME, COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) AS waiters
            FROM performance_schema.data_lock_waits w
            JOIN performance_schema.data_locks l ON l.ENGINE = w.ENGINE
                AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
            WHERE l.OBJECT_SCHEMA = ? AND l.LOCK_TYPE = 'RECORD'
            GROUP BY l.OBJECT_NAME
            """;

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtTokenIssuer issuer;
    @Autowired private JsonMapper json;
    @Autowired private Environment environment;
    @Autowired private Clock clock;

    @DynamicPropertySource
    static void benchmarkProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", HotReservationBaselineIT::isolatedUrl);
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @Test
    void measureHotReservationAndWaitlistOverHttp() throws Exception {
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        verifySeed();

        Map<Long, String> tokens = eligibleUserTokens();
        List<Long> users = List.copyOf(tokens.keySet());
        assertEquals(USERS, users.size());
        // 对照场次与热点场次共用活动和预约窗口，名额合计仍为 100。
        List<Long> spreadSessions = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            spreadSessions.add(copySession(10));
        }
        long duplicateSession = copySession(10);
        long warmupSession = copySession(12);

        Map<String, Object> results = new LinkedHashMap<>();
        results.put("startedAt", Instant.now().toString());
        results.put("schema", SCHEMA);
        results.put("mysqlVersion", jdbc.queryForObject("SELECT VERSION()", String.class));
        results.put("poolMax", jdbcPoolSize());
        boolean spreadFirst = Boolean.getBoolean("localhub.benchmark.spread-first");
        List<String> reservationOrder = spreadFirst ? List.of("spread", "hot") : List.of("hot", "spread");
        results.put("reservationOrder", reservationOrder);
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            measure(client, "/api/reservations", requests(users.subList(0, 12), List.of(warmupSession)), tokens, 12);
            for (String scenario : reservationOrder) {
                boolean hot = scenario.equals("hot");
                Measurement measured = measure(client, "/api/reservations",
                        requests(users, hot ? List.of(HOT) : spreadSessions), tokens, CLIENTS);
                results.put(scenario, measured);
                if (hot) {
                    verifyReservation(measured, HOT, 100, 130);
                } else {
                    assertStatuses(measured, 100, 400);
                    for (Long session : spreadSessions) {
                        assertEquals(0, remaining(session));
                        assertEquals(10L, countDistinctConfirmed(session));
                        assertEquals(10L, countConfirmed(session));
                    }
                }
            }

            List<Long> repeatedUser = Collections.nCopies(32, users.getFirst());
            Measurement duplicate = measure(client, "/api/reservations",
                    requests(repeatedUser, List.of(duplicateSession)), tokens, 32);
            results.put("duplicate", duplicate);
            verifyReservation(duplicate, duplicateSession, 1, 1);
            assertEquals(9, remaining(duplicateSession));

            Measurement waitlist = measure(client, "/api/waitlists",
                    requests(users.subList(0, 100), List.of(FULL)), tokens, CLIENTS);
            results.put("waitlist", waitlist);
            assertStatuses(waitlist, 100, 0);
            assertEquals(2100L, countWaiting(FULL, false));
            assertEquals(2100L, countWaiting(FULL, true));
            assertEquals(240L, countConfirmed(FULL));
            assertEquals(0, remaining(FULL));
        } finally {
            results.put("hotAfter", Map.of("confirmed", countConfirmed(HOT),
                    "distinctConfirmed", countDistinctConfirmed(HOT), "remaining", remaining(HOT)));
            results.put("fullAfter", Map.of("confirmed", countConfirmed(FULL),
                    "waiting", countWaiting(FULL, false), "remaining", remaining(FULL)));
            Path output = Path.of(System.getProperty("localhub.benchmark.report",
                    "target/hot-reservation-baseline.json")).toAbsolutePath();
            Files.createDirectories(output.getParent());
            Files.writeString(output, json.writerWithDefaultPrettyPrinter().writeValueAsString(results));
        }
    }

    private static String isolatedUrl() {
        if (SCHEMA == null || !SCHEMA.matches("localhub_bench_[0-9a-f]{12}")) {
            throw new IllegalStateException("需要独立的 localhub_bench_<12位十六进制> 数据库");
        }
        int mysqlPort = Integer.getInteger("localhub.benchmark.mysql-port", 3306);
        return "jdbc:mysql://127.0.0.1:" + mysqlPort + "/" + SCHEMA;
    }

    private void verifySeed() {
        assertEquals(100, remaining(HOT), "需要尚未压测的 5371 快照");
        assertEquals(30L, countConfirmed(HOT));
        assertEquals(0, remaining(FULL));
        assertEquals(240L, countConfirmed(FULL));
        assertEquals(2000L, countWaiting(FULL, false), "需要尚未压测的 5375 快照");
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneId.of("Asia/Shanghai")));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM activity_session s JOIN activity a ON a.id = s.activity_id
                WHERE s.id IN (?, ?) AND a.status = 'PUBLISHED' AND s.status = 'SCHEDULED'
                  AND s.booking_start_time <= ? AND s.booking_end_time > ?
                """, Integer.class, HOT, FULL, now, now), "两个场次必须处于预约窗口");
    }

    private Map<Long, String> eligibleUserTokens() {
        Map<Long, String> tokens = new LinkedHashMap<>();
        jdbc.query("""
                SELECT u.id, u.auth_version FROM app_user u
                WHERE u.status = 'ENABLED' AND u.system_role = 'USER'
                  AND NOT EXISTS (SELECT 1 FROM reservation_order r WHERE r.user_id = u.id
                    AND r.session_id IN (?, ?) AND r.status = 'CONFIRMED')
                  AND NOT EXISTS (SELECT 1 FROM waitlist_entry w WHERE w.user_id = u.id
                    AND w.session_id IN (?, ?) AND w.status = 'WAITING')
                ORDER BY u.id LIMIT ?
                """, row -> {
            long user = row.getLong("id");
            tokens.put(user, issuer.issueAccessToken(user, SystemRole.USER, row.getLong("auth_version")).getTokenValue());
        }, HOT, FULL, HOT, FULL, USERS);
        return tokens;
    }

    private long copySession(int capacity) {
        String label = "benchmark-" + UUID.randomUUID();
        assertEquals(1, jdbc.update("""
                INSERT INTO activity_session (activity_id, start_time, end_time, booking_start_time,
                    booking_end_time, location_detail, capacity, remaining_capacity, status)
                SELECT activity_id, start_time, end_time, booking_start_time, booking_end_time, ?, ?, ?, status
                FROM activity_session WHERE id = ?
                """, label, capacity, capacity, HOT));
        return jdbc.queryForObject("SELECT id FROM activity_session WHERE location_detail = ?", Long.class, label);
    }

    private Measurement measure(
            HttpClient client,
            String endpoint,
            List<Attempt> attempts,
            Map<Long, String> tokens,
            int concurrency
    ) throws Exception {
        try (var workers = Executors.newFixedThreadPool(concurrency);
             Connection monitor = DriverManager.getConnection(isolatedUrl(),
                     environment.getRequiredProperty("spring.datasource.username"),
                     environment.getRequiredProperty("spring.datasource.password"))) {
            Map<String, Long> lockCountersBefore = lockCounters(monitor);
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean done = new AtomicBoolean();
            FutureTask<LockSamples> sampling = new FutureTask<>(() -> sampleLocks(monitor, done));
            var tasks = attempts.stream().map(attempt -> workers.submit(() -> {
                start.await();
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + endpoint))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", "Bearer " + tokens.get(attempt.user()))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":" + attempt.session() + "}"))
                        .build();
                long beginning = System.nanoTime();
                try {
                    int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                    return new Reply(status, System.nanoTime() - beginning);
                } catch (IOException exception) {
                    return new Reply(0, System.nanoTime() - beginning);
                }
            })).toList();
            Thread.ofVirtual().start(sampling);
            long startNanos = System.nanoTime();
            start.countDown();
            List<Reply> replies = new ArrayList<>();
            try {
                for (var task : tasks) {
                    replies.add(task.get(25, TimeUnit.SECONDS));
                }
            } finally {
                done.set(true);
            }
            long elapsed = System.nanoTime() - startNanos;
            LockSamples sampled = sampling.get(5, TimeUnit.SECONDS);
            Map<String, Long> lockCountersAfter = lockCounters(monitor);
            lockCountersAfter.replaceAll((name, count) -> count - lockCountersBefore.getOrDefault(name, 0L));
            Map<Integer, Long> statuses = new TreeMap<>();
            replies.forEach(reply -> statuses.merge(reply.status(), 1L, Long::sum));
            long[] timings = replies.stream().mapToLong(Reply::nanos).sorted().toArray();
            return new Measurement(attempts.size(), concurrency, elapsed / 1_000_000.0, statuses,
                    percentile(timings, 0.50), percentile(timings, 0.95), percentile(timings, 0.99),
                    sampled, lockCountersAfter);
        }
    }

    private LockSamples sampleLocks(Connection monitor, AtomicBoolean done) throws Exception {
        int samples = 0;
        int withWaiters = 0;
        Map<String, Integer> peaks = new TreeMap<>();
        try (var statement = monitor.prepareStatement(LOCK_WAITS_SQL)) {
            statement.setString(1, SCHEMA);
            do {
                samples++;
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) {
                        withWaiters++;
                        do {
                            peaks.merge(rows.getString(1), rows.getInt(2), Math::max);
                        } while (rows.next());
                    }
                }
                if (!done.get()) {
                    Thread.sleep(10);
                }
            } while (!done.get());
        }
        return new LockSamples(samples, withWaiters, peaks);
    }

    private static Map<String, Long> lockCounters(Connection monitor) throws SQLException {
        Map<String, Long> counters = new TreeMap<>();
        try (var statement = monitor.createStatement();
             var rows = statement.executeQuery("""
                     SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_time','Innodb_row_lock_waits')
                     """)) {
            while (rows.next()) {
                counters.put(rows.getString(1), rows.getLong(2));
            }
        }
        return counters;
    }

    private static List<Attempt> requests(List<Long> users, List<Long> sessions) {
        return IntStream.range(0, users.size())
                .mapToObj(i -> new Attempt(users.get(i), sessions.get(i % sessions.size()))).toList();
    }

    private static double percentile(long[] timings, double rank) {
        return timings[(int) Math.ceil(rank * timings.length) - 1] / 1_000_000.0;
    }

    private static void assertStatuses(Measurement measured, long successes, long conflicts) {
        assertEquals(successes, measured.statuses().getOrDefault(200, 0L), measured.toString());
        assertEquals(conflicts, measured.statuses().getOrDefault(409, 0L), measured.toString());
        assertEquals(measured.attempts(), successes + conflicts);
    }

    private void verifyReservation(Measurement measured, long session, int accepted, long confirmed) {
        assertStatuses(measured, accepted, measured.attempts() - accepted);
        assertEquals(confirmed, countConfirmed(session));
        assertEquals(confirmed, countDistinctConfirmed(session));
        assertTrue(remaining(session) >= 0);
        if (session == HOT) {
            assertEquals(0, remaining(session));
        }
    }

    private int jdbcPoolSize() {
        return jdbc.getDataSource() instanceof HikariDataSource pool ? pool.getMaximumPoolSize() : -1;
    }

    private int remaining(long session) {
        return jdbc.queryForObject("SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, session);
    }

    private long countConfirmed(long session) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM reservation_order WHERE session_id = ? AND status = 'CONFIRMED'
                """, Long.class, session);
    }

    private long countDistinctConfirmed(long session) {
        return jdbc.queryForObject("""
                SELECT COUNT(DISTINCT user_id) FROM reservation_order WHERE session_id = ? AND status = 'CONFIRMED'
                """, Long.class, session);
    }

    private long countWaiting(long session, boolean distinct) {
        String count = distinct ? "COUNT(DISTINCT user_id)" : "COUNT(*)";
        return jdbc.queryForObject("SELECT " + count + " FROM waitlist_entry WHERE session_id = ? AND status = 'WAITING'",
                Long.class, session);
    }

    private record Attempt(long user, long session) {}
    private record Reply(int status, long nanos) {}
    private record LockSamples(int samples, int samplesWithWaiters, Map<String, Integer> peakWaitersByTable) {}
    private record Measurement(int attempts, int concurrency, double elapsedMs, Map<Integer, Long> statuses,
                               double p50Ms, double p95Ms, double p99Ms, LockSamples lockSamples,
                               Map<String, Long> globalLockCounterDelta) {}
}
