package com.localhub.outbox.integration;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.mapper.OutboxEventMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 以真实MySQL验证发布字段映射、条件领取与结果回写，不触发消息发送 */
@Tag("integration")
@ActiveProfiles("local")
@SpringBootTest(
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false",
                "localhub.messaging.rabbitmq.enabled=false"
        }
)
class OutboxPublicationMapperIT {

    private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
    private static final LocalDateTime NOW = LocalDateTime.parse("2001-01-02T03:04:05.123");
    private static final LocalDateTime NEXT_LEASE = NOW.plusMinutes(1);

    @Autowired
    private OutboxEventMapper events;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<String> fixtureIds = new ArrayList<>();

    @Test
    void candidatesShouldUsePublicationTimeAndIncludeExpiredClaimsOnly() {
        // 两套时间故意交叉：用错通知重试时间会漏查第一条，并误查第二条
        OutboxEvent due = ready(NOW.minusSeconds(20), NOW.plusHours(1));
        ready(NOW.plusSeconds(20), NOW.minusHours(1));
        OutboxEvent expired = fixture(TYPE, OutboxPublishStatus.PUBLISHING, null,
                NOW.minusSeconds(10), NOW);
        fixture(TYPE, OutboxPublishStatus.PUBLISHING, null, NOW.plusSeconds(10), NOW);
        fixture(TYPE, OutboxPublishStatus.CONFIRMED, null, null, NOW);
        fixture(TYPE, OutboxPublishStatus.DEAD, null, null, NOW);
        var done = ready(NOW.minusSeconds(40), NOW);
        assertEquals(1, events.markDone(done.getId(), NOW));
        assertEquals(0, claim(done.getId(), uuid()));
        fixture(OutboxEventType.WAITLIST_SUCCESS, null, null, null, NOW);
        fixture(OutboxEventType.ACTIVITY_CHANGED, OutboxPublishStatus.READY,
                NOW.minusSeconds(30), null, NOW);

        assertEquals(
                List.of(due.getId(), expired.getId()),
                events.selectPublishCandidateIds(TYPE, NOW, 10)
        );
        assertEquals(List.of(due.getId()), events.selectPublishCandidateIds(TYPE, NOW, 1));
    }

    @Test
    void claimShouldRejectIneligibleStatesAndOtherEventTypes() {
        List<OutboxEvent> unavailable = List.of(
                ready(NOW.plusSeconds(1), NOW.minusHours(1)),
                fixture(TYPE, OutboxPublishStatus.PUBLISHING, null, NEXT_LEASE, NOW),
                fixture(TYPE, OutboxPublishStatus.CONFIRMED, null, null, NOW),
                fixture(TYPE, OutboxPublishStatus.DEAD, null, null, NOW),
                fixture(TYPE, null, null, null, NOW),
                fixture(OutboxEventType.ACTIVITY_CHANGED, OutboxPublishStatus.READY,
                        NOW.minusSeconds(1), null, NOW)
        );

        for (OutboxEvent event : unavailable) {
            assertEquals(0, claim(event.getId(), uuid()));
            OutboxEvent saved = events.selectById(event.getId());
            assertEquals(event.getPublishStatus(), saved.getPublishStatus());
            assertEquals(event.getPublishAttemptCount(), saved.getPublishAttemptCount());
        }
    }

    @Test
    void onlyOneConcurrentClaimShouldCommitForTheSameEvent() throws Exception {
        OutboxEvent event = ready(NOW, NOW);
        String firstAttempt = uuid();
        String secondAttempt = uuid();
        CountDownLatch bothSawCandidate = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);

        try {
            var first = workers.submit(() -> claimAfterSeeingCandidate(
                    event.getId(), firstAttempt, bothSawCandidate, start
            ));
            var second = workers.submit(() -> claimAfterSeeingCandidate(
                    event.getId(), secondAttempt, bothSawCandidate, start
            ));

            assertTrue(bothSawCandidate.await(5, TimeUnit.SECONDS));
            start.countDown();
            int firstRows = first.get(8, TimeUnit.SECONDS);
            int secondRows = second.get(8, TimeUnit.SECONDS);

            assertEquals(List.of(0, 1), List.of(firstRows, secondRows).stream().sorted().toList());
            OutboxEvent saved = events.selectById(event.getId());
            assertEquals(OutboxPublishStatus.PUBLISHING, saved.getPublishStatus());
            assertEquals(1L, saved.getPublishAttemptCount());
            assertEquals(firstRows == 1 ? firstAttempt : secondAttempt, saved.getPublishAttemptId());
            assertEquals(NEXT_LEASE, saved.getPublishLeaseUntil());
            assertNull(saved.getNextPublishAt());
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void expiredClaimShouldBeReplacedAndOldAttemptCannotConfirm() {
        OutboxEvent event = fixture(TYPE, OutboxPublishStatus.PUBLISHING, null, NOW, NOW);
        String newAttempt = uuid();
        assertEquals(1, claim(event.getId(), newAttempt));

        assertEquals(0, events.markPublishConfirmed(event.getId(), TYPE, event.getPublishAttemptId(), NOW));
        OutboxEvent saved = events.selectById(event.getId());
        assertEquals(OutboxPublishStatus.PUBLISHING, saved.getPublishStatus());
        assertEquals(newAttempt, saved.getPublishAttemptId());
        assertEquals(NEXT_LEASE, saved.getPublishLeaseUntil());
        assertEquals(2L, saved.getPublishAttemptCount());
    }

    @Test
    void confirmationShouldKeepBusinessStateUnchangedAndRequireCurrentAttempt() {
        OutboxEvent event = fixture(TYPE, OutboxPublishStatus.PUBLISHING, null, NOW.minusSeconds(1), NOW);
        String attempt = event.getPublishAttemptId();
        assertEquals(1, events.markDone(event.getId(), NOW.minusDays(1)));
        assertEquals(0, events.markPublishConfirmed(event.getId(), OutboxEventType.WAITLIST_SUCCESS, attempt, NOW));

        // 到期只开放接手；还没有发生接手时，原标识仍可登记结果
        assertEquals(1, events.markPublishConfirmed(event.getId(), TYPE, attempt, NOW));
        assertEquals(0, events.markPublishConfirmed(event.getId(), TYPE, attempt, NOW));

        OutboxEvent saved = events.selectById(event.getId());
        assertEquals(OutboxPublishStatus.CONFIRMED, saved.getPublishStatus());
        assertNull(saved.getPublishAttemptId());
        assertNull(saved.getPublishLeaseUntil());
        assertNull(saved.getPublishLastError());
        assertEquals(OutboxEventStatus.DONE, saved.getStatus());
        assertEquals(NOW.minusDays(1), saved.getProcessedAt());
        assertEquals(event.getRetryCount(), saved.getRetryCount());
        assertEquals(event.getNextRetryAt(), saved.getNextRetryAt());
    }

    @Test
    void rolledBackClaimShouldLeaveTheEventAvailable() {
        OutboxEvent event = ready(NOW, NOW);
        transaction().executeWithoutResult(status -> {
            assertEquals(1, events.tryClaimForPublish(event.getId(), TYPE, uuid(), NOW, NEXT_LEASE, 5));
            status.setRollbackOnly();
        });

        OutboxEvent saved = events.selectById(event.getId());
        assertEquals(OutboxPublishStatus.READY, saved.getPublishStatus());
        assertEquals(0L, saved.getPublishAttemptCount());
        assertNull(saved.getPublishAttemptId());
        assertEquals(1, claim(event.getId(), uuid()));
    }

    @AfterEach
    void removeOnlyOwnedFixtures() {
        for (String id : fixtureIds) {
            events.deleteById(id);
            assertNull(events.selectById(id));
        }
    }

    private int claimAfterSeeingCandidate(
            String eventId,
            String attemptId,
            CountDownLatch bothSawCandidate,
            CountDownLatch start
    ) throws InterruptedException {
        assertTrue(events.selectPublishCandidateIds(TYPE, NOW, 10).contains(eventId));
        bothSawCandidate.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        return claim(eventId, attemptId);
    }

    private int claim(String eventId, String attemptId) {
        return transaction().execute(status -> events.tryClaimForPublish(
                eventId, TYPE, attemptId, NOW, NEXT_LEASE, 5
        ));
    }

    private TransactionTemplate transaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
        return transaction;
    }

    private OutboxEvent ready(LocalDateTime publishAt, LocalDateTime notificationRetryAt) {
        return fixture(TYPE, OutboxPublishStatus.READY, publishAt, null, notificationRetryAt);
    }

    private OutboxEvent fixture(
            OutboxEventType type,
            OutboxPublishStatus publication,
            LocalDateTime publishAt,
            LocalDateTime leaseUntil,
            LocalDateTime notificationRetryAt
    ) {
        OutboxEvent event = new OutboxEvent();
        event.setId(uuid());
        event.setEventType(type);
        event.setDedupKey("PUBLICATION_IT:" + event.getId());
        event.setPayload("{\"sessionId\":100}");
        event.setStatus(OutboxEventStatus.PENDING);
        event.setRetryCount(2);
        event.setNextRetryAt(notificationRetryAt);
        event.setCreatedAt(NOW.minusDays(1));
        event.setUpdatedAt(NOW.minusDays(1));
        event.setPublishStatus(publication);
        event.setNextPublishAt(publishAt);
        event.setPublishLeaseUntil(leaseUntil);
        event.setPublishAttemptCount(publication == OutboxPublishStatus.PUBLISHING ? 1L : 0L);
        if (publication == OutboxPublishStatus.PUBLISHING) {
            event.setPublishAttemptId(uuid());
            event.setPublishLastError("fixture-publish-error");
        }
        assertEquals(1, events.insert(event));
        fixtureIds.add(event.getId());
        return event;
    }

    private String uuid() {
        return UUID.randomUUID().toString();
    }
}
