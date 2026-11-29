package com.localhub.outbox.integration;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxPublicationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;

/** 通过Spring事务代理验证真实MySQL中的领取提交、回滚和回写边界 */
@Tag("integration")
@ActiveProfiles("local")
@Import(OutboxPublicationServiceIT.FixedClockConfiguration.class)
@SpringBootTest(
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false",
                "localhub.messaging.rabbitmq.enabled=false"
        }
)
class OutboxPublicationServiceIT {

    private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
    private static final Instant FIXED_INSTANT = Instant.parse("2001-01-02T03:04:05.123456789Z");
    private static final LocalDateTime NOW = LocalDateTime.parse("2001-01-02T03:04:05.123");
    private static final long LEASE_SECONDS = 30L;

    @Autowired
    private OutboxPublicationService publication;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JdbcTemplate jdbc;
    @MockitoSpyBean
    private OutboxEventMapper events;

    private final List<String> fixtureIds = new ArrayList<>();

    @Test
    void claimShouldBeCommittedWhenTheNonTransactionalCallerGetsTheReceipt() {
        OutboxEvent event = ready(NOW);

        OutboxPublicationClaim claim = publication.claimForPublish(
                event.getId(),
                TYPE,
                LEASE_SECONDS
        ).orElseThrow();

        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        OutboxEvent committed = readInAnotherTransaction(event.getId());
        assertEquals(event.getId(), claim.eventId());
        assertEquals(TYPE, claim.eventType());
        assertEquals(committed.getPayload(), claim.payloadJson());
        assertEquals(OutboxPublishStatus.PUBLISHING, committed.getPublishStatus());
        assertEquals(claim.attemptId(), committed.getPublishAttemptId());
        assertEquals(1L, committed.getPublishAttemptCount());
        assertEquals(NOW, committed.getUpdatedAt());
        assertEquals(NOW.plusSeconds(LEASE_SECONDS), committed.getPublishLeaseUntil());
    }

    @Test
    void unavailableEventShouldReturnEmptyWithoutRecordingAnAttempt() {
        OutboxEvent event = ready(NOW.plusSeconds(1));

        assertTrue(publication.claimForPublish(
                event.getId(),
                TYPE,
                LEASE_SECONDS
        ).isEmpty());

        OutboxEvent unchanged = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.READY, unchanged.getPublishStatus());
        assertEquals(0L, unchanged.getPublishAttemptCount());
        assertNull(unchanged.getPublishAttemptId());
    }

    @Test
    void claimShouldRollBackIfReadingThePayloadFails() {
        OutboxEvent event = ready(NOW);
        IllegalStateException readFailure = new IllegalStateException("模拟读取事件正文失败");
        doAnswer(invocation -> {
            // 只替换领取后的正文读取，前面的UPDATE仍然执行真实SQL
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED,
                    TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            throw readFailure;
        }).when(events).selectById(event.getId());

        assertSame(readFailure, assertThrows(IllegalStateException.class, () -> publication.claimForPublish(
                event.getId(),
                TYPE,
                LEASE_SECONDS
        )));

        // 直接查询数据库，避开本用例故意替换的Mapper读取
        var saved = jdbc.queryForMap("""
                SELECT publish_status, publish_attempt_count, publish_attempt_id, publish_lease_until
                FROM outbox_event WHERE id = ?
                """, event.getId());
        assertEquals("READY", saved.get("publish_status"));
        assertEquals(0L, ((Number) saved.get("publish_attempt_count")).longValue());
        assertNull(saved.get("publish_attempt_id"));
        assertNull(saved.get("publish_lease_until"));
    }

    @Test
    void confirmationShouldRejectTheOldReceiptAfterAnotherAttemptTakesOver() {
        OutboxEvent event = ready(NOW);
        OutboxPublicationClaim oldClaim = publication.claimForPublish(
                event.getId(), TYPE, LEASE_SECONDS
        ).orElseThrow();
        // 缩短本测试记录的有效期来模拟到期，不等待实际时钟流逝
        jdbc.update(
                "UPDATE outbox_event SET publish_lease_until = ? WHERE id = ?",
                NOW,
                event.getId()
        );
        OutboxPublicationClaim currentClaim = publication.claimForPublish(
                event.getId(), TYPE, LEASE_SECONDS
        ).orElseThrow();

        assertFalse(publication.confirmPublished(oldClaim));
        assertEquals(currentClaim.attemptId(), readInAnotherTransaction(event.getId()).getPublishAttemptId());
        assertTrue(publication.confirmPublished(currentClaim));
        assertFalse(publication.confirmPublished(currentClaim));

        OutboxEvent confirmed = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.CONFIRMED, confirmed.getPublishStatus());
        assertEquals(2L, confirmed.getPublishAttemptCount());
        assertEquals(event.getStatus(), confirmed.getStatus());
        assertNull(confirmed.getPublishAttemptId());
    }

    @Test
    void requiredShouldJoinAnOuterTransactionRatherThanCommitIndependently() {
        OutboxEvent event = ready(NOW);
        transaction().executeWithoutResult(status -> {
            assertTrue(publication.claimForPublish(
                    event.getId(), TYPE, LEASE_SECONDS
            ).isPresent());
            // 服务已经返回凭证，但外层事务仍在，回滚会撤销领取
            status.setRollbackOnly();
        });

        OutboxEvent saved = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.READY, saved.getPublishStatus());
        assertEquals(0L, saved.getPublishAttemptCount());
    }

    @Test
    void failedPublishShouldWaitTenSecondsBeforeBecomingEligibleAgain() {
        OutboxEvent event = ready(NOW);
        OutboxPublicationClaim claim = claim(event);

        assertTrue(publication.recordPublishFailure(
                claim,
                new IllegalStateException("不应持久化的异常正文")
        ));
        assertFalse(publication.recordPublishFailure(claim, new IllegalStateException()));

        OutboxEvent saved = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.READY, saved.getPublishStatus());
        assertEquals(NOW.plusSeconds(10), saved.getNextPublishAt());
        assertEquals("IllegalStateException", saved.getPublishLastError());
        assertEquals(1L, saved.getPublishAttemptCount());
        assertEquals(event.getStatus(), saved.getStatus());
        assertEquals(event.getNextRetryAt(), saved.getNextRetryAt());
        assertNull(saved.getPublishAttemptId());
        assertNull(saved.getPublishLeaseUntil());
        assertTrue(publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).isEmpty());

        // 用扫描参数验证退避截止的边界，不等待真实时间
        assertFalse(events.selectPublishCandidateIds(TYPE, NOW.plusSeconds(10).minusNanos(1_000_000), 20)
                .contains(event.getId()));
        assertTrue(events.selectPublishCandidateIds(TYPE, NOW.plusSeconds(10), 20).contains(event.getId()));
    }

    @Test
    void fifthFailedPublishShouldBecomeDeadWithoutSchedulingAnotherAttempt() {
        OutboxEvent event = ready(NOW, 4L);
        OutboxPublicationClaim claim = claim(event);

        assertTrue(publication.recordPublishFailure(claim, new IllegalStateException()));

        OutboxEvent saved = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.DEAD, saved.getPublishStatus());
        assertEquals(5L, saved.getPublishAttemptCount());
        assertEquals("IllegalStateException", saved.getPublishLastError());
        assertNull(saved.getNextPublishAt());
        assertNull(saved.getPublishAttemptId());
        assertNull(saved.getPublishLeaseUntil());
        assertTrue(publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).isEmpty());
    }

    @Test
    void expiredFifthClaimShouldBecomeDeadWithoutGrantingASixthClaim() {
        OutboxEvent event = ready(NOW, 4L);
        OutboxPublicationClaim finalClaim = claim(event);

        assertTrue(publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).isEmpty());
        assertEquals(finalClaim.attemptId(), readInAnotherTransaction(event.getId()).getPublishAttemptId());

        // 模拟最后一次领取后的进程崩溃，未留下发送结果
        expireClaim(event.getId());
        assertTrue(events.selectPublishCandidateIds(TYPE, NOW, 20).contains(event.getId()));
        assertTrue(publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).isEmpty());

        OutboxEvent saved = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.DEAD, saved.getPublishStatus());
        assertEquals(5L, saved.getPublishAttemptCount());
        assertEquals("PublishAttemptLimitReached", saved.getPublishLastError());
        assertNull(saved.getNextPublishAt());
        assertNull(saved.getPublishAttemptId());
        assertNull(saved.getPublishLeaseUntil());
    }

    @Test
    void oldClaimCannotRecordFailureAfterTakeover() {
        OutboxEvent event = ready(NOW);
        OutboxPublicationClaim oldClaim = claim(event);
        expireClaim(event.getId());
        OutboxPublicationClaim currentClaim = claim(event);

        assertFalse(publication.recordPublishFailure(oldClaim, new IllegalStateException()));

        OutboxEvent saved = readInAnotherTransaction(event.getId());
        assertEquals(OutboxPublishStatus.PUBLISHING, saved.getPublishStatus());
        assertEquals(currentClaim.attemptId(), saved.getPublishAttemptId());
        assertEquals(2L, saved.getPublishAttemptCount());
        assertNull(saved.getPublishLastError());
    }

    @AfterEach
    void removeOnlyOwnedFixtures() {
        for (String id : fixtureIds) {
            jdbc.update("DELETE FROM outbox_event WHERE id = ?", id);
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox_event WHERE id = ?",
                    Integer.class,
                    id
            ));
        }
    }

    @Test
    void consumptionBeforeConfirmationStopsFailureAndExpiredClaimRecovery() {
        var event = ready(NOW, 4L);
        var claim = claim(event);
        assertEquals(1, events.markDone(event.getId(), NOW));
        assertFalse(publication.recordPublishFailure(claim, new IllegalStateException("测试发送失败")));
        assertFalse(publication.recordInvalidPayload(claim));
        expireClaim(event.getId());

        assertTrue(publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).isEmpty());
        assertEquals(OutboxPublishStatus.PUBLISHING, events.selectById(event.getId()).getPublishStatus());
        assertTrue(publication.confirmPublished(claim));
    }

    @Test
    void invalidPayloadTerminatesOnlyTheCurrentPublishAttempt() {
        var event = ready(NOW);
        var old = claim(event);
        expireClaim(event.getId());
        var current = claim(event);
        assertFalse(publication.recordInvalidPayload(old));
        assertTrue(publication.recordInvalidPayload(current));

        var stored = events.selectById(event.getId());
        assertEquals(OutboxEventStatus.PENDING, stored.getStatus());
        assertEquals(OutboxPublishStatus.DEAD, stored.getPublishStatus());
        assertEquals(2L, stored.getPublishAttemptCount());
        assertEquals("InvalidWaitlistCapacityPayload", stored.getPublishLastError());
        assertNull(stored.getNextPublishAt());
        assertNull(stored.getPublishLeaseUntil());
    }

    private OutboxEvent readInAnotherTransaction(String id) {
        return transaction().execute(status -> events.selectById(id));
    }

    private TransactionTemplate transaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        return transaction;
    }

    private OutboxEvent ready(LocalDateTime nextPublishAt) {
        return ready(nextPublishAt, 0L);
    }

    private OutboxPublicationClaim claim(OutboxEvent event) {
        return publication.claimForPublish(event.getId(), TYPE, LEASE_SECONDS).orElseThrow();
    }

    private void expireClaim(String eventId) {
        assertEquals(1, jdbc.update(
                "UPDATE outbox_event SET publish_lease_until = ? WHERE id = ?",
                NOW,
                eventId
        ));
    }

    private OutboxEvent ready(LocalDateTime nextPublishAt, long attemptCount) {
        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID().toString());
        event.setEventType(TYPE);
        event.setDedupKey("PUBLICATION_SERVICE_IT:" + event.getId());
        event.setPayload("{\"sessionId\":100}");
        event.setStatus(OutboxEventStatus.PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(NOW);
        event.setCreatedAt(NOW.minusDays(1));
        event.setUpdatedAt(NOW.minusDays(1));
        event.setPublishStatus(OutboxPublishStatus.READY);
        event.setNextPublishAt(nextPublishAt);
        event.setPublishAttemptCount(attemptCount);
        assertEquals(1, events.insert(event));
        fixtureIds.add(event.getId());
        return event;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfiguration {
        /** 使用非UTC时区与亚毫秒精度，验证Service显式转换到UTC毫秒 */
        @Bean
        @Primary
        Clock publicationTestClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneId.of("Asia/Shanghai"));
        }
    }
}
