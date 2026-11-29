package com.localhub.waitlist.integration;

import com.localhub.waitlist.job.WaitlistMaintenanceJob;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 在独立 MySQL 测试库内验证候补终态的有界提交、回滚和恢复。 */
@Tag("integration")
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "localhub.settlement.schema", matches = "localhub_settlement_it_[0-9a-f]{12}")
@Import(WaitlistSettlementBatchIT.TestClock.class)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.hot-reservation.enabled=false",
        "localhub.activity.detail-warmup.enabled=false"
})
class WaitlistSettlementBatchIT {
    private static final String SCHEMA = System.getProperty("localhub.settlement.schema");
    private static final Instant TEST_TIME = Instant.parse("2026-11-23T08:00:00Z");
    private static final Clock CLOCK = Clock.fixed(TEST_TIME, ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final int FIRST_BATCH_SIZE = 500;
    private static final int CONTINUATION_BATCH_SIZE = 750;
    private static final int LARGE_SESSION_SIZE = FIRST_BATCH_SIZE + CONTINUATION_BATCH_SIZE + 7;
    private static final int REMAINING_CAPACITY = 3;
    private final String fixtureKey = "settlement-" + UUID.randomUUID();
    private long categoryId;
    private long venueId;
    private long activityId;
    private List<Long> users;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private WaitlistEntryMapper entries;
    @Autowired private WaitlistMaintenanceService maintenance;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void isolatedDatabase(DynamicPropertyRegistry registry) {
        String port = System.getProperty("localhub.settlement.port", "3306");
        registry.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:" + port + "/" + SCHEMA + "?rewriteBatchedStatements=true");
        byte[] testKey = new byte[32];
        new SecureRandom().nextBytes(testKey);
        registry.add("localhub.jwt.secret-base64", () -> Base64.getEncoder().encodeToString(testKey));
    }

    @BeforeEach
    void createFixture() {
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM activity_session", Integer.class),
                "使用空的隔离测试库，避免清理已存在的候补");
        jdbc.batchUpdate("INSERT INTO app_user(email, password_hash, display_name) VALUES (?, 'fixture', ?)",
                IntStream.range(0, LARGE_SESSION_SIZE).mapToObj(index -> {
                    String key = fixtureKey + "-" + index;
                    return new Object[]{key + "@example.invalid", key};
                }).toList());
        users = jdbc.queryForList("SELECT id FROM app_user WHERE display_name LIKE ? ORDER BY id",
                Long.class, fixtureKey + "-%");
        categoryId = insert("INSERT INTO activity_category(name) VALUES (?)", fixtureKey);
        venueId = insert("INSERT INTO venue(name, city, address, contact_phone) VALUES (?, '测试市', '地址', '1')",
                fixtureKey);
        activityId = insert("""
                INSERT INTO activity(category_id, venue_id, creator_id, title, summary, description, status)
                VALUES (?, ?, ?, ?, '摘要', '说明', 'PUBLISHED')
                """, categoryId, venueId, users.getFirst(), fixtureKey);
    }

    @AfterEach
    void deleteFixture() {
        if (!SCHEMA.equals(jdbc.queryForObject("SELECT DATABASE()", String.class))) {
            return;
        }
        jdbc.update("""
                DELETE FROM waitlist_entry WHERE session_id IN (SELECT id FROM activity_session WHERE activity_id = ?)
                """, activityId);
        jdbc.update("DELETE FROM activity_session WHERE activity_id = ?", activityId);
        jdbc.update("DELETE FROM activity WHERE id = ?", activityId);
        jdbc.update("DELETE FROM venue WHERE id = ?", venueId);
        jdbc.update("DELETE FROM activity_category WHERE id = ?", categoryId);
        jdbc.update("DELETE FROM app_user WHERE display_name LIKE ?", fixtureKey + "-%");
    }

    @Test
    void smallSessionRunsBeforeLargeSessionsLaterBatches() {
        long large = dueSession(LARGE_SESSION_SIZE);
        long small = dueSession(2);
        long terminal = insert("""
                INSERT INTO waitlist_entry(user_id, session_id, status, processed_at)
                VALUES (?, ?, 'CANCELLED', ?)
                """, users.getFirst(), large, NOW.minusMinutes(5));
        var transactionsBySession = new ArrayList<Batch>();
        var job = new WaitlistMaintenanceJob(entries, (session, limit) -> {
            int settled = maintenance.settleSession(session, limit);
            if (transactionsBySession.isEmpty()) {
                assertEquals(users.subList(0, FIRST_BATCH_SIZE), jdbc.queryForList("""
                        SELECT user_id FROM waitlist_entry
                        WHERE session_id = ? AND status = 'EXPIRED'
                        ORDER BY joined_at, id
                        """, Long.class, large));
            }
            transactionsBySession.add(new Batch(session, limit, settled));
            return settled;
        }, CLOCK);

        job.run();

        assertEquals(List.of(new Batch(large, FIRST_BATCH_SIZE, FIRST_BATCH_SIZE),
                new Batch(small, FIRST_BATCH_SIZE, 2),
                new Batch(large, CONTINUATION_BATCH_SIZE, CONTINUATION_BATCH_SIZE),
                new Batch(large, CONTINUATION_BATCH_SIZE, 7)), transactionsBySession);
        assertEquals(0, count(large, "WAITING"));
        assertEquals(LARGE_SESSION_SIZE, count(large, "EXPIRED"));
        assertEquals(2, count(small, "EXPIRED"));
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, terminal));
        assertEquals(REMAINING_CAPACITY, capacity(large));
        assertEquals(REMAINING_CAPACITY, capacity(small));
        job.run();
        assertEquals(4, transactionsBySession.size());
    }

    @Test
    void rollbackSkipsBrokenSessionForThisRoundAndLaterRoundsRecheckEligibility() {
        long large = dueSession(FIRST_BATCH_SIZE + 3);
        long small = dueSession(1);
        var boundary = new TransactionTemplate(transactions);
        boundary.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var job = new WaitlistMaintenanceJob(entries, (session, limit) -> {
            if (session == large) {
                boundary.executeWithoutResult(ignored -> {
                    assertEquals(FIRST_BATCH_SIZE, maintenance.settleSession(large, limit));
                    throw new IllegalStateException("注入已更新批次的事务回滚");
                });
            }
            return maintenance.settleSession(session, limit);
        }, CLOCK);

        job.run();

        assertEquals(FIRST_BATCH_SIZE + 3, count(large, "WAITING"));
        assertEquals(0, count(large, "EXPIRED"));
        assertEquals(1, count(small, "EXPIRED"));
        var previouslyScanned = entries.selectSessionIdsNeedingSettlement(0L, NOW, 100);
        assertEquals(List.of(large), previouslyScanned);
        jdbc.update("UPDATE activity_session SET booking_end_time = ? WHERE id = ?", NOW.plusMinutes(5), large);
        assertEquals(0, maintenance.settleSession(previouslyScanned.getFirst()));
        assertEquals(FIRST_BATCH_SIZE + 3, count(large, "WAITING"));

        jdbc.update("UPDATE activity_session SET status = 'CANCELLED' WHERE id = ?", large);
        new WaitlistMaintenanceJob(entries, maintenance, CLOCK).run();
        assertEquals(0, count(large, "WAITING"));
        assertEquals(FIRST_BATCH_SIZE + 3, count(large, "FAILED"));
        assertEquals(List.of("场次已取消"), jdbc.queryForList(
                "SELECT DISTINCT failure_reason FROM waitlist_entry WHERE session_id = ?", String.class, large));
        assertEquals(REMAINING_CAPACITY, capacity(large));
    }

    @Test
    void concurrentSettlementUsesDistinctBatches() throws Exception {
        long sessionId = dueSession(FIRST_BATCH_SIZE + 7);
        var starts = new CountDownLatch(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Callable<Integer> task = () -> {
                starts.countDown();
                assertTrue(starts.await(5, TimeUnit.SECONDS));
                return maintenance.settleSession(sessionId);
            };
            var first = workers.submit(task);
            var second = workers.submit(task);
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(List.of(7, FIRST_BATCH_SIZE), results.stream().sorted().toList());
        }
        assertEquals(0, count(sessionId, "WAITING"));
        assertEquals(FIRST_BATCH_SIZE + 7, count(sessionId, "EXPIRED"));
        assertEquals(REMAINING_CAPACITY, capacity(sessionId));
    }

    private long dueSession(int waiting) {
        long id = insert("""
                INSERT INTO activity_session(activity_id, start_time, end_time, booking_start_time, booking_end_time,
                                              capacity, remaining_capacity)
                VALUES (?, ?, ?, ?, ?, 12, ?)
                """, activityId, NOW.plusHours(1), NOW.plusHours(2), NOW.minusHours(2), NOW.minusMinutes(1),
                REMAINING_CAPACITY);
        jdbc.batchUpdate("INSERT INTO waitlist_entry(user_id, session_id, joined_at) VALUES (?, ?, ?)",
                users.subList(0, waiting).stream().map(user -> new Object[]{user, id, NOW.minusHours(1)}).toList());
        return id;
    }

    private long insert(String sql, Object... arguments) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < arguments.length; index++) {
                statement.setObject(index + 1, arguments[index]);
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    private int count(long sessionId, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM waitlist_entry WHERE session_id = ? AND status = ?",
                Integer.class, sessionId, status);
    }

    private int capacity(long sessionId) {
        return jdbc.queryForObject("SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class,
                sessionId);
    }

    private record Batch(long sessionId, int limit, int settled) {
    }

    @TestConfiguration
    static class TestClock {
        @Bean @Primary Clock settlementClock() {
            return CLOCK;
        }
    }
}
