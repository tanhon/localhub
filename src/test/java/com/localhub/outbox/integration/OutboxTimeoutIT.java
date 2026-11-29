package com.localhub.outbox.integration;

import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.job.OutboxEventProcessingJob;
import com.localhub.outbox.job.OutboxTaskMonitor;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxTaskStatusMapper;
import com.localhub.outbox.service.OutboxEventFailureService;
import com.localhub.outbox.service.OutboxEventProcessingService;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.jdbc.JdbcConnection;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 只用专属用户和事件验证真实 MySQL 等锁与连接池耗尽。 */
@Tag("integration")
@ActiveProfiles("local")
@Import(OutboxTimeoutIT.ClockConfiguration.class)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.hot-reservation.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=0"
})
class OutboxTimeoutIT {
    private static final Instant START = Instant.parse("2000-01-03T03:04:05Z");
    private static final AtomicReference<Instant> TIME = new AtomicReference<>(START);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private HikariDataSource pool;
    @Autowired private AppUserMapper users;
    @Autowired private OutboxEventMapper events;
    @Autowired private OutboxTaskStatusMapper status;
    @Autowired private OutboxTaskMonitor monitor;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private OutboxEventService writer;
    @Autowired private OutboxEventProcessingService processor;
    @Autowired private OutboxEventFailureService failures;
    @Autowired private Clock clock;
    private final List<String> fixtureKeys = new ArrayList<>();
    private final List<Long> fixtureUsers = new ArrayList<>();

    @DynamicPropertySource
    static void jwtTestKey(DynamicPropertyRegistry registry) {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        registry.add("localhub.jwt.secret-base64", () -> Base64.getEncoder().encodeToString(secret));
    }

    @BeforeEach
    void guardScanRange() {
        TIME.set(START);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE next_retry_at < ?",
                Integer.class, utc(START.plusSeconds(86_400))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rowLockWaitEndsAndLaterEventSucceedsThenBlockedEventRecovers(boolean duringNotification) throws Exception {
        var fixtures = List.of(createPending(), createPending()).stream()
                .sorted(Comparator.comparing(Fixture::eventId))
                .toList();
        Fixture blocked = fixtures.getFirst();
        Fixture later = fixtures.getLast();
        OutboxEventProcessingJob job = newJob();
        var before = status.selectNotificationStatus(utc(START), utc(START.minusSeconds(30)));
        assertEquals(2, before.dueCount());
        assertEquals(utc(START), before.oldestDueCreatedAt());

        // 锁配额独立于应用连接池。通知插入会在校验外键时等待被锁的用户。
        try (var holder = DriverManager.getConnection(pool.getJdbcUrl(), pool.getUsername(), pool.getPassword())) {
            holder.setAutoCommit(false);
            try {
                if (duringNotification) {
                    holdLock(holder, "SELECT id FROM app_user WHERE id=? FOR UPDATE", blocked.userId());
                } else {
                    holdLock(holder, "SELECT id FROM outbox_event WHERE id=? FOR UPDATE", blocked.eventId());
                }
                long start = System.nanoTime();
                job.run();
                long roundMillis = elapsedMillis(start);
                System.out.printf("OUTBOX_TIMEOUT phase=%s elapsed_ms=%d%n",
                        duringNotification ? "process" : "claim", roundMillis);
                assertTrue(roundMillis >= 1_500 && roundMillis < 5_500,
                        "整轮应在一次约 2 秒的 SQL 超时后结束，实际毫秒 " + roundMillis);

                var waiting = events.selectById(blocked.eventId());
                assertEquals(OutboxEventStatus.PENDING, waiting.getStatus());
                assertEquals(0, waiting.getRetryCount());
                assertEquals(0, notificationCount(blocked));
                if (duringNotification) {
                    assertNotNull(waiting.getProcessingAttemptId());
                } else {
                    assertNull(waiting.getProcessingAttemptId());
                }
                assertDoneOnce(later);
                var snapshot = status.selectNotificationStatus(utc(START), utc(START.minusSeconds(30)));
                assertEquals(before.pendingCount() - 1, snapshot.pendingCount());
                assertEquals(duringNotification ? 0 : 1, snapshot.dueCount());
                assertEquals(duringNotification ? null : utc(START), snapshot.oldestDueCreatedAt());
            } finally {
                holder.rollback();
            }
        }

        TIME.set(START.plusSeconds(31));
        assertEquals(1, status.selectNotificationStatus(utc(TIME.get()), utc(START)).dueCount());
        job.run();
        assertDoneOnce(blocked);
        assertDoneOnce(later);
    }

    @Test
    void poolExhaustionBoundsBorrowTimeAndTheSameJobResumesAfterRelease() throws Exception {
        Fixture event = createPending();
        OutboxEventProcessingJob job = newJob();
        try (var held = pool.getConnection()) {
            var props = held.unwrap(JdbcConnection.class).getPropertySet();
            assertEquals(2_000, props.getIntegerProperty(PropertyKey.connectTimeout).getValue());
            assertEquals(8_000, props.getIntegerProperty(PropertyKey.socketTimeout).getValue());

            long start = System.nanoTime();
            assertThrows(SQLTransientConnectionException.class, pool::getConnection);
            long borrowMillis = elapsedMillis(start);
            System.out.printf("OUTBOX_TIMEOUT phase=pool-borrow default_ms=%d configured_ms=%d elapsed_ms=%d%n",
                    new HikariConfig().getConnectionTimeout(), pool.getConnectionTimeout(), borrowMillis);
            assertEquals(3_000, pool.getConnectionTimeout());
            assertTrue(borrowMillis >= 2_500 && borrowMillis < 5_500);
            start = System.nanoTime();
            job.run();
            System.out.printf("OUTBOX_TIMEOUT phase=scan-with-exhausted-pool elapsed_ms=%d%n", elapsedMillis(start));
        }

        var pending = events.selectById(event.eventId());
        assertEquals(OutboxEventStatus.PENDING, pending.getStatus());
        assertEquals(0, pending.getRetryCount());
        assertNull(pending.getProcessingAttemptId());
        job.run();
        assertDoneOnce(event);
    }

    @Test
    void statusSnapshotsSeparatePublicationAndNotificationFailures() {
        Fixture notification = createPending();
        LocalDateTime now = utc(START);
        LocalDateTime recentSince = utc(START.minusSeconds(30));
        var notificationBefore = status.selectNotificationStatus(now, recentSince);
        var publicationBefore = status.selectPublicationStatus(now, recentSince);
        var consumptionBefore = status.selectConsumptionStatus();
        String signal = UUID.randomUUID().toString();
        String publicationKey = "OUTBOX_TIMEOUT_PUBLICATION:" + signal;
        fixtureKeys.add(publicationKey);
        jdbc.update("""
                INSERT INTO outbox_event(id,event_type,dedup_key,payload,status,next_retry_at,
                    publish_status,next_publish_at,created_at,updated_at)
                VALUES (?, 'WAITLIST_CAPACITY_AVAILABLE', ?, JSON_OBJECT('sessionId', 1606), 'PENDING', ?,
                    'READY', ?, ?, ?)
                """, signal, publicationKey, now, now, now, now);

        var publicationReady = status.selectPublicationStatus(now, recentSince);
        assertEquals(publicationBefore.pendingCount() + 1, publicationReady.pendingCount());
        assertEquals(publicationBefore.dueCount() + 1, publicationReady.dueCount());
        assertEquals(notificationBefore, status.selectNotificationStatus(now, recentSince));
        assertEquals(consumptionBefore, status.selectConsumptionStatus());

        jdbc.update("UPDATE outbox_event SET publish_attempt_count=1, next_publish_at=? WHERE id=?",
                now.plusSeconds(10), signal);
        var publicationRetry = status.selectPublicationStatus(now, recentSince);
        assertEquals(publicationBefore.dueCount(), publicationRetry.dueCount());
        assertEquals(publicationBefore.retryingCount() + 1, publicationRetry.retryingCount());
        assertEquals(now, publicationRetry.oldestPendingCreatedAt());
        assertEquals(signal, publicationRetry.oldestPendingEventId());

        jdbc.update("UPDATE outbox_event SET publish_status='DEAD' WHERE id=?", signal);
        var publicationDead = status.selectPublicationStatus(now, recentSince);
        assertEquals(publicationBefore.pendingCount(), publicationDead.pendingCount());
        assertEquals(publicationBefore.dueCount(), publicationDead.dueCount());
        assertEquals(publicationBefore.deadCount() + 1, publicationDead.deadCount());
        assertEquals(publicationBefore.recentDeadCount() + 1, publicationDead.recentDeadCount());

        jdbc.update("UPDATE outbox_event SET status='DEAD', updated_at=? WHERE id=?", now, notification.eventId());
        var notificationDead = status.selectNotificationStatus(now, recentSince);
        assertEquals(notificationBefore.dueCount() - 1, notificationDead.dueCount());
        assertEquals(notificationBefore.deadCount() + 1, notificationDead.deadCount());
        assertEquals(notificationBefore.recentDeadCount() + 1, notificationDead.recentDeadCount());
        assertEquals(publicationDead, status.selectPublicationStatus(now, recentSince));

        jdbc.update("""
                UPDATE outbox_event SET publish_status='PUBLISHING', publish_attempt_id=?, publish_lease_until=?
                WHERE id=?
                """, signal, now.plusSeconds(30), signal);
        assertEquals(consumptionBefore, status.selectConsumptionStatus());
        var confirmedAt = now.plusSeconds(2);
        assertEquals(1, events.markPublishConfirmed(signal, OutboxEventType.WAITLIST_CAPACITY_AVAILABLE,
                signal, confirmedAt));
        var expectedCount = consumptionBefore == null ? 1L : consumptionBefore.pendingCount() + 1L;
        assertEquals(new OutboxTaskStatusMapper.ConsumptionSnapshot(expectedCount, signal, confirmedAt),
                status.selectConsumptionStatus());
        var detail = writer.getEventForAdmin(UUID.fromString(signal));
        assertEquals(1606L, detail.sessionId());
        assertEquals("CONFIRMED", detail.publishStatus().name());
        assertEquals(OutboxEventStatus.PENDING, detail.status());
        assertEquals(1, events.markDone(signal, confirmedAt.plusSeconds(1)));
        assertEquals(consumptionBefore, status.selectConsumptionStatus());
        jdbc.update("UPDATE outbox_event SET publish_status='DEAD' WHERE id=?", signal);
        assertEquals(publicationBefore, status.selectPublicationStatus(now, recentSince));
    }

    private OutboxEventProcessingJob newJob() {
        return new OutboxEventProcessingJob(events, processor, failures, clock, monitor);
    }

    private Fixture createPending() {
        var user = new AppUser();
        String name = "outbox_timeout_" + UUID.randomUUID().toString().replace("-", "");
        user.setEmail(name + "@example.com");
        user.setDisplayName(name);
        user.setPasswordHash("integration-fixture-not-for-login");
        user.setStatus(AppUserStatus.ENABLED);
        user.setSystemRole(SystemRole.USER);
        assertEquals(1, users.insert(user));
        fixtureUsers.add(user.getId());

        long waitlist = ThreadLocalRandom.current().nextLong(1_000_000_000_000L, 9_000_000_000_000L);
        String key = "WAITLIST_SUCCESS:" + waitlist;
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class, key));
        fixtureKeys.add(key);
        new TransactionTemplate(transactions).executeWithoutResult(
                status -> writer.recordWaitlistSuccess(user.getId(), waitlist, 9001L, "测试活动"));
        String id = jdbc.queryForObject("SELECT id FROM outbox_event WHERE dedup_key=?", String.class, key);
        return new Fixture(id, key, user.getId());
    }

    private void assertDoneOnce(Fixture event) {
        var row = events.selectById(event.eventId());
        assertEquals(OutboxEventStatus.DONE, row.getStatus());
        assertEquals(0, row.getRetryCount());
        assertNull(row.getProcessingAttemptId());
        assertEquals(1, notificationCount(event));
    }

    private int notificationCount(Fixture event) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notification WHERE dedup_key=?",
                Integer.class, event.dedupKey());
    }

    @AfterEach
    void removeOwnedFixtures() {
        for (String key : fixtureKeys) {
            jdbc.update("DELETE FROM notification WHERE dedup_key=?", key);
            jdbc.update("DELETE FROM outbox_event WHERE dedup_key=?", key);
        }
        for (long id : fixtureUsers) {
            jdbc.update("DELETE FROM app_user WHERE id=?", id);
        }
    }

    private static void holdLock(Connection connection, String sql, Object key) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setObject(1, key);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
            }
        }
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static long elapsedMillis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private record Fixture(String eventId, String dedupKey, long userId) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {
        @Bean @Primary Clock outboxTestClock() {
            Clock clock = mock(Clock.class);
            when(clock.instant()).thenAnswer(invocation -> TIME.get());
            when(clock.getZone()).thenReturn(ZoneId.of("Asia/Shanghai"));
            return clock;
        }
    }
}
