package com.localhub.outbox.integration;

import com.localhub.outbox.job.OutboxTaskMonitor;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.exception.BusinessException;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.outbox.domain.*;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxPublicationQuery;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.job.OutboxEventProcessingJob;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxEventRetryLogMapper;
import com.localhub.outbox.service.*;
import com.localhub.user.domain.*;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.dao.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 使用真实MySQL检查Outbox提交、回滚、恢复和并发互斥
 *
 * <p>不使用测试大事务，REQUIRES_NEW按真实边界提交；四个任务关闭，历史扫描范围预检，专属数据显式清理
 */
@Tag("integration")
@ActiveProfiles("local")
@Import(OutboxIT.ClockConfiguration.class)
@SpringBootTest(properties = {"localhub.waitlist.maintenance.enabled=false", "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false"})
class OutboxIT {
    private static final Instant START = Instant.parse("2000-01-02T03:04:05Z");
    private static final AtomicReference<Instant> TIME = new AtomicReference<>(START);
    private static final String SECRET = newSecret();
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AppUserMapper users;
    @Autowired private OutboxEventService writer;
    @Autowired private OutboxEventProcessingService processor;
    @Autowired private OutboxEventFailureService failures;
    @Autowired private OutboxEventRetryService retries;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private Clock clock;
    @MockitoSpyBean private OutboxEventMapper events;
    @MockitoSpyBean private NotificationMapper notifications;
    @MockitoSpyBean private OutboxEventRetryLogMapper retryLogs;
    private final List<String> fixtureKeys = new ArrayList<>();
    private final List<Long> fixtureUsers = new ArrayList<>();
    private final List<String> fixtureRetryIds = new ArrayList<>();
    private Long userId;
    private boolean workersStopped = true;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> SECRET);
    }

    @BeforeEach
    void prepareOwnedUserAndGuardHistoricalScanRange() {
        TIME.set(START);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE next_retry_at < ?",
                Integer.class, utc(START.plusSeconds(86_400))), "历史扫描范围有已有数据，停止测试，不执行扫描任务");
        var user = new AppUser();
        user.setEmail("outbox-it+" + UUID.randomUUID() + "@example.com");
        user.setDisplayName("outbox_" + UUID.randomUUID().toString().replace("-", ""));
        user.setPasswordHash("integration-fixture-not-for-login");
        user.setStatus(AppUserStatus.ENABLED);
        user.setSystemRole(SystemRole.USER);
        assertEquals(1, users.insert(user));
        userId = user.getId();
        fixtureUsers.add(userId);
    }

    @Test
    void writer_shouldRequireExistingTransactionAndWriteNothingOtherwise() {
        assertThrows(IllegalTransactionStateException.class,
                () -> writer.recordWaitlistSuccess(userId, 300L, 9001L, "活动"));
    }

    @Test
    void writer_shouldCommitPendingEventAndRejectDuplicateBusinessKey() {
        var event = createPending();
        assertEquals(OutboxEventType.WAITLIST_SUCCESS, event.getEventType());
        assertEquals(OutboxEventStatus.PENDING, event.getStatus());
        assertEquals(utc(START), event.getNextRetryAt());
        var before = row(event.getId());
        long waitlistId = waitlistId(event);
        assertThrows(DuplicateKeyException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(
                status -> writer.recordWaitlistSuccess(userId, waitlistId, 9001L, "活动")));
        assertEquals(before, row(event.getId()));
        assertEquals(0, notificationCount(event));
    }

    @Test
    void processor_shouldCommitNotificationAndDoneTogetherAndRepeatShouldNotResetReadState() {
        var event = createPending();
        var claim = requireClaim(event.getId());
        assertTrue(processor.processOne(claim));
        var done = events.selectByIdForUpdate(event.getId());
        assertEquals(OutboxEventStatus.DONE, done.getStatus());
        assertEquals(utc(START), done.getProcessedAt());
        assertEquals(1, notificationCount(event));
        var notification = jdbc.queryForMap("SELECT * FROM notification WHERE dedup_key = ?", event.getDedupKey());
        assertEquals(userId.longValue(), ((Number) notification.get("user_id")).longValue());
        assertEquals(9001L, ((Number) notification.get("biz_id")).longValue());
        jdbc.update("UPDATE notification SET is_read = 1, read_at = ?, updated_at = ? WHERE dedup_key = ?",
                utc(START), utc(START), event.getDedupKey());
        var read = jdbc.queryForMap("SELECT * FROM notification WHERE dedup_key = ?", event.getDedupKey());
        assertFalse(claimAndProcess(event.getId()));
        assertFalse(failures.recordFailure(claim, new IllegalStateException("late failure")));
        assertEquals(read, jdbc.queryForMap("SELECT * FROM notification WHERE dedup_key = ?", event.getDedupKey()));
    }

    @Test
    void markDoneFailure_shouldRollbackNotificationThenFailureRecordShouldCommitSeparately() {
        var event = createPending();
        var claim = requireClaim(event.getId());
        doReturn(0).when(events).markProcessingDone(eq(claim), any());
        assertThrows(BusinessException.class, () -> processor.processOne(claim));
        assertEquals(0, notificationCount(event));
        assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
        assertTrue(failures.recordFailure(claim, new IllegalStateException("PRIVATE_CONTENT")));
        var retry = events.selectById(event.getId());
        assertEquals(1, retry.getRetryCount());
        assertEquals(utc(START.plusSeconds(10)), retry.getNextRetryAt());
        assertEquals("IllegalStateException", retry.getLastError());
        assertNull(retry.getProcessedAt());
        assertFalse(claimAndProcess(event.getId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero", "exception"})
    void notificationFailure_shouldLeaveCommittedEventPending(String scenario) {
        var event = createPending();
        if (scenario.equals("zero")) doReturn(0).when(notifications).insert(any(Notification.class));
        else doThrow(new DataAccessResourceFailureException("TEST_DB_FAILURE"))
                .when(notifications).insert(any(Notification.class));
        assertThrows(RuntimeException.class, () -> claimAndProcess(event.getId()));
        assertEquals(0, notificationCount(event));
        var pending = events.selectById(event.getId());
        assertEquals(OutboxEventStatus.PENDING, pending.getStatus());
        assertEquals(0, pending.getRetryCount());
        assertEquals(event.getPayload(), pending.getPayload());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null"})
    void invalidPayload_shouldFailWithoutNotification(String payload) {
        var event = createPending();
        jdbc.update("UPDATE outbox_event SET payload = ? WHERE id = ?", payload, event.getId());
        assertThrows(RuntimeException.class, () -> claimAndProcess(event.getId()));
        assertEquals(0, notificationCount(event));
        assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
    }

    @Test
    void failureRecording_shouldPersistBackoffAndDeadWithoutRevivingIt() {
        var event = createPending();
        jdbc.update("UPDATE outbox_event SET payload = '{}' WHERE id = ?", event.getId());
        int[] delays = {10, 30, 60, 120, 0};
        for (int i = 0; i < delays.length; i++) {
            var claim = requireClaim(event.getId());
            RuntimeException error = assertThrows(RuntimeException.class, () -> processor.processOne(claim));
            assertTrue(failures.recordFailure(claim, error));
            assertFalse(failures.recordFailure(claim, error));
            var retry = events.selectById(event.getId());
            assertEquals(i + 1, retry.getRetryCount());
            assertEquals(utc(TIME.get().plusSeconds(delays[i])), retry.getNextRetryAt());
            assertEquals(i == 4 ? OutboxEventStatus.DEAD : OutboxEventStatus.PENDING, retry.getStatus());
            if (i < 4) {
                assertFalse(claimAndProcess(event.getId()));
                TIME.set(TIME.get().plusSeconds(delays[i]));
            }
        }
        assertFalse(claimAndProcess(event.getId()));
        assertFalse(events.selectPendingIds(null, utc(TIME.get()), 20).contains(event.getId()));
        assertEquals(0, notificationCount(event));
    }

    @Test
    void requiresNewFailureRecord_shouldSurviveUnrelatedOuterRollback() {
        var event = createPending();
        var claim = requireClaim(event.getId());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertTrue(failures.recordFailure(claim, new IllegalStateException()));
            status.setRollbackOnly();
        });
        assertEquals(1, events.selectById(event.getId()).getRetryCount());
    }

    @Test
    void scanner_shouldExcludeFinishedAndFutureEventsButIncludeExactDueTime() {
        var due = createPending();
        var done = createPending();
        var dead = createPending();
        var future = createPending();
        jdbc.update("UPDATE outbox_event SET status = 'DONE' WHERE id = ?", done.getId());
        jdbc.update("UPDATE outbox_event SET status = 'DEAD' WHERE id = ?", dead.getId());
        jdbc.update("UPDATE outbox_event SET next_retry_at = ? WHERE id = ?", utc(START.plusMillis(1)), future.getId());
        assertEquals(List.of(due.getId()), events.selectPendingIds(null, utc(START), 20));
    }

    @Test
    void scanners_shouldSelectOnlyTheirOwnEventTypes() {
        var waitlist = createPending();
        var activity = createRoutingFixture(OutboxEventType.ACTIVITY_CHANGED, OutboxEventStatus.PENDING, null);
        var signal = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.READY
        );

        assertEquals(List.of(waitlist.getId(), activity.getId()).stream().sorted().toList(),
                events.selectPendingIds(null, utc(START), 20));
        var publicationIds = events.selectPublishCandidateIds(signal.getEventType(), utc(START), 20);
        assertTrue(publicationIds.contains(signal.getId()));
        assertFalse(publicationIds.contains(waitlist.getId()));
        assertFalse(publicationIds.contains(activity.getId()));
    }

    @Test
    void notificationServices_shouldLeaveRabbitMqSignalsUnchangedEvenWhenCalledById() {
        var pendingSignal = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.READY
        );
        var deadSignal = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.DEAD, OutboxPublishStatus.DEAD
        );
        var pendingBefore = row(pendingSignal.getId());
        var deadBefore = row(deadSignal.getId());
        var request = newRetryRequest("已排查");

        assertNull(processor.claim(pendingSignal.getId()));
        var unrelatedClaim = new OutboxProcessingClaim(pendingSignal.getId(), UUID.randomUUID().toString());
        assertFalse(processor.processOne(unrelatedClaim));
        assertFalse(failures.recordFailure(unrelatedClaim, new IllegalStateException()));
        // 让业务状态也为 DEAD，证明重试被事件类型拒绝，而不是被状态检查拒绝
        var rejected = assertThrows(BusinessException.class,
                () -> retries.retryDeadEvent(userId, UUID.fromString(deadSignal.getId()), request));

        assertEquals(ErrorCode.NOT_FOUND, rejected.getErrorCode());
        assertNull(retryLogs.selectById(request.requestId().toString()));
        assertEquals(pendingBefore, row(pendingSignal.getId()));
        assertEquals(deadBefore, row(deadSignal.getId()));
        assertEquals(0, notificationCount(pendingSignal));
    }

    @Test
    void notificationAdminPage_shouldExcludePublishDeadFromCountAndRecords() {
        var state = OutboxEventStatus.PENDING;
        long baseline = events.countForAdmin(state);
        var local = createPending();
        // 发送已停止，但业务状态仍是 PENDING；不能混入通知管理列表
        var signal = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, state, OutboxPublishStatus.DEAD
        );
        var anchor = jdbc.queryForObject("SELECT MAX(updated_at) FROM outbox_event", LocalDateTime.class)
                .plusSeconds(1);
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor, local.getId());
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor.plusSeconds(1), signal.getId());

        var page = writer.listEventsForAdmin(new AdminOutboxEventQuery(state, 1, 1));

        assertEquals(baseline + 1, page.total());
        assertEquals(List.of(local.getId()), page.records().stream().map(item -> item.id()).toList());
        assertEquals(OutboxPublishStatus.DEAD, events.selectById(signal.getId()).getPublishStatus());
    }

    @Test
    void publicationAdminPage_shouldOnlyShowPendingBusinessEventsWithTheRequestedPublishStatus() {
        long baseline = events.countPublicationsForAdmin(OutboxPublishStatus.DEAD);
        var dead = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.DEAD
        );
        var ready = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.READY
        );
        var completed = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.DONE, OutboxPublishStatus.DEAD
        );
        var notification = createDead();
        var anchor = jdbc.queryForObject("SELECT MAX(updated_at) FROM outbox_event", LocalDateTime.class)
                .plusSeconds(1);
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor, dead.getId());
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor.plusSeconds(1), ready.getId());
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor.plusSeconds(2), notification.getId());
        jdbc.update("UPDATE outbox_event SET updated_at=? WHERE id=?", anchor.plusSeconds(3), completed.getId());

        var page = writer.listPublicationsForAdmin(new AdminOutboxPublicationQuery(null, 1, 1));

        assertEquals(baseline + 1, page.total());
        assertEquals(1, page.records().size());
        var result = page.records().getFirst();
        assertEquals(dead.getId(), result.id());
        assertEquals(dead.getEventType(), result.eventType());
        assertEquals(OutboxPublishStatus.DEAD, result.publishStatus());
        assertEquals(5L, result.publishAttemptCount());
        assertEquals("PublishAttemptLimitReached", result.publishLastError());
        assertEquals(anchor, result.updatedAt());
        assertEquals(OutboxPublishStatus.DEAD, writer.getEventForAdmin(UUID.fromString(completed.getId())).publishStatus());
    }

    @Test
    void manualPublicationRetry_shouldRestoreOnlyPublicationStateAndKeepTheSameEventId() {
        var event = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.DEAD
        );
        var request = newRetryRequest("已修复路由");
        var eventId = UUID.fromString(event.getId());
        var original = events.selectById(event.getId());

        retries.retryDeadPublication(userId, eventId, request);
        var restored = events.selectById(event.getId());
        assertEquals(OutboxPublishStatus.READY, restored.getPublishStatus());
        assertEquals(0L, restored.getPublishAttemptCount());
        assertEquals(utc(START), restored.getNextPublishAt());
        assertNull(restored.getPublishLastError());
        assertEquals(original.getPayload(), restored.getPayload());
        assertEquals(original.getDedupKey(), restored.getDedupKey());
        assertEquals(original.getStatus(), restored.getStatus());
        assertEquals(original.getRetryCount(), restored.getRetryCount());
        assertEquals(original.getNextRetryAt(), restored.getNextRetryAt());

        var audit = retryLogs.selectById(request.requestId().toString());
        assertNotNull(audit);
        assertEquals(event.getId(), audit.getEventId());
        assertEquals(userId, audit.getOperatorId());
        assertEquals("已修复路由", audit.getReason());
        assertEquals(OutboxEventRetryAction.PUBLICATION_RETRY, audit.getAction());
        assertEquals(5, audit.getPreviousRetryCount());
        assertEquals("PublishAttemptLimitReached", audit.getPreviousError());

        // 模拟消费完成但发布状态为 DEAD。原请求重放仍成功，新请求不能再恢复。
        jdbc.update("UPDATE outbox_event SET publish_status='DEAD', status='DONE' WHERE id=?", event.getId());
        retries.retryDeadPublication(userId, eventId, request);
        assertEquals(OutboxPublishStatus.DEAD, events.selectById(event.getId()).getPublishStatus());
        var conflict = assertThrows(BusinessException.class, () ->
                retries.retryDeadPublication(userId, eventId, newRetryRequest("再次重发")));
        assertEquals(ErrorCode.CONFLICT, conflict.getErrorCode());
        assertTrue(conflict.getMessage().contains("已完成业务处理"));
        assertEquals(0, events.restoreDeadPublication(event.getId(), utc(START)));
    }

    @Test
    void manualPublicationRetry_shouldRejectNotificationAndRollBackAuditIfRestoreFails() {
        var notification = createDead();
        var request = newRetryRequest("已排查");
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(BusinessException.class, () ->
                retries.retryDeadPublication(userId, UUID.fromString(notification.getId()), request)).getErrorCode());
        assertNull(retryLogs.selectById(request.requestId().toString()));

        var event = createRoutingFixture(
                OutboxEventType.WAITLIST_CAPACITY_AVAILABLE, OutboxEventStatus.PENDING, OutboxPublishStatus.DEAD
        );
        var before = row(event.getId());
        doReturn(0).when(events).restoreDeadPublication(eq(event.getId()), any());
        assertEquals(ErrorCode.CONFLICT, assertThrows(BusinessException.class, () ->
                retries.retryDeadPublication(userId, UUID.fromString(event.getId()), request)).getErrorCode());
        assertNull(retryLogs.selectById(request.requestId().toString()));
        assertEquals(before, row(event.getId()));
    }

    @Test
    void scanner_shouldFollowUuidOrderWithStrictCursorAndBatchLimit() {
        var owned = new ArrayList<OutboxEvent>();
        for (int i = 0; i < 4; i++) owned.add(createPending());
        owned.sort(Comparator.comparing(OutboxEvent::getId));
        for (int i = 0; i < owned.size(); i++) {
            // 故意让到期先后与ID顺序相反，验证扫描只按ID排序
            jdbc.update("UPDATE outbox_event SET next_retry_at=? WHERE id=?",
                    utc(START.minusSeconds(i)), owned.get(i).getId());
        }
        var ids = owned.stream().map(OutboxEvent::getId).toList();

        assertEquals(ids.subList(0, 2), events.selectPendingIds(null, utc(START), 2));
        assertEquals(ids.subList(2, 4), events.selectPendingIds(ids.get(1), utc(START), 2));
        assertTrue(events.selectPendingIds(ids.getLast(), utc(START), 2).isEmpty());
        assertEquals(ids, events.selectPendingIds(null, utc(START), 20));
    }

    @ParameterizedTest
    @EnumSource(OutboxEventStatus.class)
    void adminQuery_shouldFilterCountAndPageMetadataWithoutChangingRows(OutboxEventStatus state) {
        long baseline = events.countForAdmin(state);
        var owned = new ArrayList<OutboxEvent>();
        for (int i = 0; i < 3; i++) owned.add(createPending());
        // 将专属记录放到当前列表前部，不要求开发数据库完全为空
        LocalDateTime anchor = jdbc.queryForObject("SELECT MAX(updated_at) FROM outbox_event", LocalDateTime.class)
                .plusSeconds(1);
        var matching = owned.subList(0, 2);
        for (var event : matching) {
            jdbc.update("""
                    UPDATE outbox_event
                    SET status=?, retry_count=?, last_error=?, processed_at=?, updated_at=?
                    WHERE id=?
                    """, state.getDatabaseValue(), state == OutboxEventStatus.DEAD ? 5 : 1,
                    state == OutboxEventStatus.DONE ? null : "IllegalStateException",
                    state == OutboxEventStatus.DONE ? anchor : null, anchor, event.getId());
        }
        var other = owned.getLast();
        var otherState = state == OutboxEventStatus.DEAD ? OutboxEventStatus.PENDING : OutboxEventStatus.DEAD;
        jdbc.update("UPDATE outbox_event SET status=?, updated_at=? WHERE id=?",
                otherState.getDatabaseValue(), anchor.plusSeconds(1), other.getId());
        var before = owned.stream().map(event -> row(event.getId())).toList();
        var expected = matching.stream().map(OutboxEvent::getId).sorted(Comparator.reverseOrder()).toList();

        var first = writer.listEventsForAdmin(new AdminOutboxEventQuery(state, 1, 1));
        var second = writer.listEventsForAdmin(new AdminOutboxEventQuery(state, 2, 1));

        assertEquals(baseline + 2, first.total());
        assertEquals(baseline + 2, first.totalPages());
        assertEquals(List.of(expected.getFirst()), first.records().stream().map(item -> item.id()).toList());
        assertEquals(List.of(expected.getLast()), second.records().stream().map(item -> item.id()).toList());
        var response = first.records().getFirst();
        var full = events.selectById(response.id());
        assertEquals(full.getEventType(), response.eventType());
        assertEquals(full.getDedupKey(), response.dedupKey());
        assertEquals(state, response.status());
        assertEquals(full.getRetryCount(), response.retryCount());
        assertEquals(full.getLastError(), response.lastError());
        assertEquals(full.getNextRetryAt(), response.nextRetryAt());
        assertEquals(full.getCreatedAt(), response.createdAt());
        assertEquals(anchor, response.updatedAt());

        var metadata = events.selectPageForAdmin(state, 0, 2);
        assertEquals(expected, metadata.stream().map(OutboxEvent::getId).toList());
        assertTrue(metadata.stream().allMatch(event -> event.getPayload() == null && event.getProcessedAt() == null));
        assertEquals(before, owned.stream().map(event -> row(event.getId())).toList());
        for (var event : owned) assertEquals(0, notificationCount(event));
        verify(events, never()).selectByIdForUpdate(anyString());
        verify(events, never()).markDone(anyString(), any());
        verify(events, never()).markProcessingDone(any(), any());
        verify(events, never()).markFailure(any(), anyInt(), anyString());
    }

    @Test
    void adminQuery_shouldReturnEmptyRecordsBeyondLastPageWithoutChangingRows() {
        var event = createPending();
        var before = row(event.getId());
        long total = events.countForAdmin(OutboxEventStatus.PENDING);

        var page = writer.listEventsForAdmin(new AdminOutboxEventQuery(OutboxEventStatus.PENDING,
                Integer.MAX_VALUE, 100));

        assertEquals(total, page.total());
        assertTrue(page.records().isEmpty());
        verify(events, never()).selectPageForAdmin(any(), anyLong(), anyInt());
        assertEquals(before, row(event.getId()));
        assertEquals(0, notificationCount(event));
    }

    @Test
    void job_shouldProcess20ThenRemainingEventOnNextInvocation() {
        var owned = new ArrayList<OutboxEvent>();
        for (int i = 0; i < 21; i++) owned.add(createPending());
        var job = new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class));
        job.run();
        assertEquals(20, owned.stream().filter(event -> events.selectById(event.getId()).getStatus() == OutboxEventStatus.DONE).count());
        assertEquals(20, owned.stream().mapToInt(this::notificationCount).sum());
        job.run();
        assertTrue(owned.stream().allMatch(event -> events.selectById(event.getId()).getStatus() == OutboxEventStatus.DONE));
        assertEquals(21, owned.stream().mapToInt(this::notificationCount).sum());
    }

    @Test
    void job_shouldRecordBadEventAndStillCommitGoodEvent() {
        var bad = createPending();
        var good = createPending();
        jdbc.update("UPDATE outbox_event SET payload = '{}', next_retry_at = ? WHERE id = ?",
                utc(START.minusSeconds(1)), bad.getId());
        new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class)).run();
        assertEquals(OutboxEventStatus.PENDING, events.selectById(bad.getId()).getStatus());
        assertEquals(1, events.selectById(bad.getId()).getRetryCount());
        assertEquals(0, notificationCount(bad));
        assertEquals(OutboxEventStatus.DONE, events.selectById(good.getId()).getStatus());
        assertEquals(1, notificationCount(good));
    }

    @Test
    void concurrentProcessors_shouldCommitOnlyOneNotification() throws Exception {
        var event = createPending();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        workersStopped = false;
        try {
            var start = new CountDownLatch(1);
            Callable<Boolean> task = () -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("启动信号超时");
                return claimAndProcess(event.getId());
            };
            Future<Boolean> first = pool.submit(task);
            Future<Boolean> second = pool.submit(task);
            start.countDown();
            boolean firstResult = first.get(15, TimeUnit.SECONDS);
            boolean secondResult = second.get(15, TimeUnit.SECONDS);
            assertNotEquals(firstResult, secondResult);
            assertEquals(1, notificationCount(event));
            assertEquals(OutboxEventStatus.DONE, events.selectById(event.getId()).getStatus());
        } finally {
            pool.shutdownNow();
            workersStopped = pool.awaitTermination(10, TimeUnit.SECONDS);
            assertTrue(workersStopped, "工作线程未结束，停止清理以免与提交竞争");
        }
    }

    @Test
    void notificationAlreadyExists_shouldCompleteWithoutResettingReadState() {
        var event = createPending();
        claimAndProcess(event.getId());
        jdbc.update("UPDATE notification SET is_read=1, read_at=? WHERE dedup_key=?", utc(START), event.getDedupKey());
        var before = jdbc.queryForMap("SELECT * FROM notification WHERE dedup_key=?", event.getDedupKey());
        // 模拟一次人工重放，既有通知必须被识别，不重新改成未读
        jdbc.update("UPDATE outbox_event SET status='PENDING', processed_at=NULL WHERE id=?", event.getId());
        assertTrue(claimAndProcess(event.getId()));
        assertEquals(before, jdbc.queryForMap("SELECT * FROM notification WHERE dedup_key=?", event.getDedupKey()));
        assertEquals(1, notificationCount(event));
    }

    @Test
    void wrongExistingNotification_shouldNotBeTreatedAsSuccessfulReplay() {
        var event = createPending();
        claimAndProcess(event.getId());
        jdbc.update("UPDATE notification SET biz_id=9002 WHERE dedup_key=?", event.getDedupKey());
        jdbc.update("UPDATE outbox_event SET status='PENDING', processed_at=NULL WHERE id=?", event.getId());
        assertThrows(BusinessException.class, () -> claimAndProcess(event.getId()));
        assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
        assertEquals(9002L, jdbc.queryForObject("SELECT biz_id FROM notification WHERE dedup_key=?", Long.class, event.getDedupKey()));
    }

    @Test
    void persistentFailureRecordingError_shouldAllowLaterGoodEventAndRevisitFailedEvents() {
        var owned = new ArrayList<OutboxEvent>();
        for (int i = 0; i < 21; i++) owned.add(createPending());
        // UUID没有创建先后含义，按实际扫描顺序选择前20条坏事件和最后一条正常事件
        owned.sort(Comparator.comparing(OutboxEvent::getId));
        var badEvents = owned.subList(0, 20);
        var laterGood = owned.getLast();
        for (var event : badEvents) {
            jdbc.update("UPDATE outbox_event SET payload='{}', next_retry_at=? WHERE id=?",
                    utc(START.minusSeconds(1)), event.getId());
        }
        doThrow(new DataAccessResourceFailureException("TEST_FAILURE_RECORDING_UNAVAILABLE"))
                .when(events).markFailure(any(OutboxEvent.class), anyInt(), anyString());
        var job = new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class));
        job.run();
        assertEquals(OutboxEventStatus.PENDING, events.selectById(laterGood.getId()).getStatus());
        assertEquals(0, notificationCount(laterGood));
        verify(events, never()).selectByIdForUpdate(laterGood.getId());

        // 即使前20条完全无法保存失败记录，下一轮仍能处理正常事件
        job.run();
        assertEquals(OutboxEventStatus.DONE, events.selectById(laterGood.getId()).getStatus());
        assertEquals(1, notificationCount(laterGood));
        verify(events).selectPendingIds(badEvents.getLast().getId(), utc(START), 20);

        // 回到头部后，尚在租约期内的坏事件不再领取
        job.run();
        verify(events, times(2)).selectPendingIds(null, utc(START), 20);
        verify(events, times(20)).markFailure(any(OutboxEvent.class), anyInt(), anyString());

        // 失败回写未提交，租约到期后仍可重试且不消耗失败次数
        TIME.set(START.plusSeconds(30));
        job.run();
        verify(events).selectPendingIds(null, utc(TIME.get()), 20);
        verify(events, times(40)).markFailure(any(OutboxEvent.class), anyInt(), anyString());
        for (var event : badEvents) {
            assertEquals(0, events.selectById(event.getId()).getRetryCount());
            assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
            assertEquals(0, notificationCount(event));
        }
        assertEquals(1, notificationCount(laterGood));
    }

    @ParameterizedTest
    @ValueSource(ints = {21, 22})
    void job_shouldRevisitNewlyDueLowerIdAfterWrapAndAvoidDuplicatesAfterRestart(int count) {
        var owned = new ArrayList<OutboxEvent>();
        for (int i = 0; i < count; i++) owned.add(createPending());
        owned.sort(Comparator.comparing(OutboxEvent::getId));
        var laterDue = owned.getFirst();
        jdbc.update("UPDATE outbox_event SET next_retry_at=? WHERE id=?",
                utc(START.plusSeconds(1)), laterDue.getId());
        var job = new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class));

        job.run();
        assertEquals(20, owned.stream().mapToInt(this::notificationCount).sum());
        TIME.set(START.plusSeconds(1));

        // count=21时尾部为空，count=22时尾部不足一批，两条路径都应重置游标
        job.run();
        assertEquals(count - 1, owned.stream().mapToInt(this::notificationCount).sum());
        assertEquals(OutboxEventStatus.PENDING, events.selectById(laterDue.getId()).getStatus());
        job.run();
        assertTrue(owned.stream().allMatch(event -> events.selectById(event.getId()).getStatus() == OutboxEventStatus.DONE));
        assertEquals(count, owned.stream().mapToInt(this::notificationCount).sum());

        // 重建Job模拟游标丢失后的重新扫描，不重复生成已完成事件的通知
        new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class)).run();
        assertEquals(count, owned.stream().mapToInt(this::notificationCount).sum());
        for (var event : owned) assertEquals(1, notificationCount(event));
    }

    @Test
    void manualRetry_shouldCommitAuditAndRestoreBeforeConsumerRunsAndReplayShouldNotResetDone() {
        var event = createDead();
        var request = newRetryRequest("  已修复  ");
        retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request);

        var pending = events.selectById(event.getId());
        assertEquals(OutboxEventStatus.PENDING, pending.getStatus());
        assertEquals(0, pending.getRetryCount());
        assertEquals(utc(START), pending.getNextRetryAt());
        assertNull(pending.getProcessedAt());
        assertEquals(event.getCreatedAt(), pending.getCreatedAt());
        assertEquals(event.getPayload(), pending.getPayload());
        assertEquals(event.getDedupKey(), pending.getDedupKey());
        assertEquals(event.getLastError(), pending.getLastError());
        assertEquals(0, notificationCount(event));
        var log = retryLogs.selectById(request.requestId().toString());
        assertEquals(event.getId(), log.getEventId());
        assertEquals(userId, log.getOperatorId());
        assertEquals("已修复", log.getReason());
        assertEquals(5, log.getPreviousRetryCount());
        assertEquals("IllegalStateException", log.getPreviousError());
        assertEquals(utc(START), log.getCreatedAt());

        new OutboxEventProcessingJob(events, processor, failures, clock, mock(OutboxTaskMonitor.class)).run();
        assertEquals(OutboxEventStatus.DONE, events.selectById(event.getId()).getStatus());
        assertEquals(1, notificationCount(event));
        var done = row(event.getId());
        var audit = jdbc.queryForMap("SELECT * FROM outbox_event_retry_log WHERE id=?", request.requestId().toString());
        retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request);
        assertEquals(done, row(event.getId()));
        assertEquals(audit, jdbc.queryForMap("SELECT * FROM outbox_event_retry_log WHERE id=?", request.requestId().toString()));
        assertEquals(1, notificationCount(event));
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero", "exception"})
    void manualRetry_restoreFailureShouldRollbackAlreadyInsertedAudit(String scenario) {
        var event = createDead();
        var request = newRetryRequest("已排查");
        var before = row(event.getId());
        if (scenario.equals("zero")) {
            doReturn(0).when(events).restoreDeadForRetry(eq(event.getId()), any());
            assertEquals(ErrorCode.CONFLICT,
                    assertThrows(BusinessException.class, () -> retries.retryDeadEvent(userId,
                            UUID.fromString(event.getId()), request)).getErrorCode());
        } else {
            doThrow(new DataAccessResourceFailureException("TEST_RESTORE_UNAVAILABLE"))
                    .when(events).restoreDeadForRetry(eq(event.getId()), any());
            assertThrows(DataAccessResourceFailureException.class,
                    () -> retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request));
        }
        verify(retryLogs).insert(any(OutboxEventRetryLog.class));
        assertNull(retryLogs.selectById(request.requestId().toString()));
        assertEquals(before, row(event.getId()));
        assertEquals(0, notificationCount(event));
    }

    @ParameterizedTest
    @ValueSource(strings = {"zero", "exception"})
    void manualRetry_auditFailureShouldLeaveEventDead(String scenario) {
        var event = createDead();
        var request = newRetryRequest("已排查");
        var before = row(event.getId());
        if (scenario.equals("zero")) {
            doReturn(0).when(retryLogs).insert(any(OutboxEventRetryLog.class));
            assertThrows(BusinessException.class,
                    () -> retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request));
        } else {
            doThrow(new DataAccessResourceFailureException("TEST_AUDIT_UNAVAILABLE"))
                    .when(retryLogs).insert(any(OutboxEventRetryLog.class));
            assertThrows(DataAccessResourceFailureException.class,
                    () -> retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request));
        }
        verify(events, never()).restoreDeadForRetry(anyString(), any());
        assertNull(retryLogs.selectById(request.requestId().toString()));
        assertEquals(before, row(event.getId()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualRetry_concurrentRequestsForSameEventShouldRestoreOnce(boolean sameRequest) throws Exception {
        var event = createDead();
        var first = newRetryRequest("已排查");
        var second = sameRequest ? first : newRetryRequest("另一次请求");
        var outcomes = runRetryPair(event, first, event, second);

        assertEquals(sameRequest ? 2 : 1, outcomes.stream().filter(Objects::isNull).count());
        if (!sameRequest) assertTrue(outcomes.contains(ErrorCode.CONFLICT));
        verify(events).restoreDeadForRetry(eq(event.getId()), any());
        assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event_retry_log WHERE event_id=?",
                Integer.class, event.getId()));
        assertEquals(0, notificationCount(event));
    }

    @Test
    void manualRetry_sameRequestIdRacingAcrossEventsShouldUseUniqueKeyAndRollbackLoser() throws Exception {
        var first = createDead();
        var second = createDead();
        var request = newRetryRequest("已排查");
        var bothMissed = new CountDownLatch(2);
        // 强制两个事务都经历查重未命中的窗口，唯一约束、插入和恢复仍使用真实数据库
        doAnswer(invocation -> {
            bothMissed.countDown();
            if (!bothMissed.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("查重同步超时");
            return null;
        }).when(retryLogs).selectById(request.requestId().toString());

        var outcomes = runRetryPair(first, request, second, request);

        assertEquals(1, outcomes.stream().filter(Objects::isNull).count());
        assertTrue(outcomes.contains(ErrorCode.CONFLICT));
        String winner = jdbc.queryForObject("SELECT event_id FROM outbox_event_retry_log WHERE id=?",
                String.class, request.requestId().toString());
        for (var event : List.of(first, second)) {
            var actual = events.selectById(event.getId());
            assertEquals(event.getId().equals(winner) ? OutboxEventStatus.PENDING : OutboxEventStatus.DEAD,
                    actual.getStatus());
            assertEquals(event.getId().equals(winner) ? 0 : 5, actual.getRetryCount());
        }
        verify(events).restoreDeadForRetry(eq(winner), any());
    }

    @Test
    void manualRetry_oldRequestShouldNotResetNewDeadRoundButNewRequestMayRestoreIt() {
        var event = createDead();
        var first = newRetryRequest("已排查");
        retries.retryDeadEvent(userId, UUID.fromString(event.getId()), first);
        // 模拟后续一轮再次达到停止条件，不重复验证既有自动退避算法
        jdbc.update("UPDATE outbox_event SET status='DEAD', retry_count=5 WHERE id=?", event.getId());
        var before = row(event.getId());
        retries.retryDeadEvent(userId, UUID.fromString(event.getId()), first);
        assertEquals(before, row(event.getId()));

        var next = newRetryRequest("再次排查后重新申请");
        retries.retryDeadEvent(userId, UUID.fromString(event.getId()), next);
        assertEquals(OutboxEventStatus.PENDING, events.selectById(event.getId()).getStatus());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event_retry_log WHERE event_id=?",
                Integer.class, event.getId()));
    }

    @Test
    void delayedFailureShouldNotConsumeTheRestoredEventsRetryBudget() throws Exception {
        var event = createPending();
        String eventId = event.getId();
        jdbc.update("UPDATE outbox_event SET payload = '{}' WHERE id = ?", eventId);

        var rolledBack = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        workersStopped = false;
        try {
            var delayed = pool.submit(() -> {
                var claim = requireClaim(eventId);
                var error = assertThrows(RuntimeException.class, () -> processor.processOne(claim));
                rolledBack.countDown();
                assertTrue(release.await(15, TimeUnit.SECONDS));
                return failures.recordFailure(claim, error);
            });
            assertTrue(rolledBack.await(15, TimeUnit.SECONDS));
            TIME.set(START.plusSeconds(30));
            for (int delay : new int[]{10, 30, 60, 120, 0}) {
                var claim = requireClaim(eventId);
                var error = assertThrows(RuntimeException.class, () -> processor.processOne(claim));
                assertTrue(failures.recordFailure(claim, error));
                TIME.updateAndGet(now -> now.plusSeconds(delay));
            }
            assertEquals(OutboxEventStatus.DEAD, events.selectById(eventId).getStatus());
            retries.retryDeadEvent(userId, UUID.fromString(eventId), newRetryRequest("人工恢复通知"));
            release.countDown();

            boolean recorded = delayed.get(15, TimeUnit.SECONDS);
            var restored = events.selectById(eventId);
            assertAll(
                    () -> assertFalse(recorded, "旧失败不得回写人工恢复后的事件"),
                    () -> assertEquals(0, restored.getRetryCount(), "新一轮应保有完整重试额度"),
                    () -> assertEquals(utc(TIME.get()), restored.getNextRetryAt())
            );
        } finally {
            release.countDown();
            pool.shutdownNow();
            workersStopped = pool.awaitTermination(10, TimeUnit.SECONDS);
            assertTrue(workersStopped, "旧尝试工作线程未结束");
        }
    }

    @Test
    void expiredClaimCanBeTakenOverWithoutConsumingTheRetryBudget() {
        var event = createPending();
        String eventId = event.getId();
        var abandoned = requireClaim(eventId);
        assertNull(processor.claim(eventId));
        assertFalse(events.selectPendingIds(null, utc(TIME.get()), 20).contains(eventId));

        TIME.set(START.plusSeconds(30));
        assertTrue(events.selectPendingIds(null, utc(TIME.get()), 20).contains(eventId));
        var replacement = requireClaim(eventId);
        assertNotEquals(abandoned.attemptId(), replacement.attemptId());
        assertFalse(processor.processOne(abandoned));
        assertFalse(failures.recordFailure(abandoned, new IllegalStateException("late failure")));
        assertEquals(0, events.selectById(eventId).getRetryCount());
        assertEquals(0, notificationCount(event));

        assertTrue(processor.processOne(replacement));
        assertEquals(OutboxEventStatus.DONE, events.selectById(eventId).getStatus());
        assertEquals(1, notificationCount(event));
    }

    private OutboxProcessingClaim requireClaim(String eventId) {
        var claim = processor.claim(eventId);
        assertNotNull(claim, "应领取已到期的待处理事件 " + eventId);
        return claim;
    }

    private boolean claimAndProcess(String eventId) {
        var claim = processor.claim(eventId);
        return claim != null && processor.processOne(claim);
    }

    private OutboxEvent createDead() {
        var event = createPending();
        jdbc.update("UPDATE outbox_event SET status='DEAD', retry_count=5, last_error='IllegalStateException' WHERE id=?",
                event.getId());
        return events.selectById(event.getId());
    }

    private RetryOutboxEventRequest newRetryRequest(String reason) {
        var id = UUID.randomUUID();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event_retry_log WHERE id=?",
                Integer.class, id.toString()));
        fixtureRetryIds.add(id.toString());
        return new RetryOutboxEventRequest(id, reason);
    }

    private List<ErrorCode> runRetryPair(
            OutboxEvent firstEvent, RetryOutboxEventRequest firstRequest,
            OutboxEvent secondEvent, RetryOutboxEventRequest secondRequest) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        workersStopped = false;
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> attemptRetry(firstEvent, firstRequest, start));
            var second = pool.submit(() -> attemptRetry(secondEvent, secondRequest, start));
            start.countDown();
            return Arrays.asList(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            workersStopped = pool.awaitTermination(10, TimeUnit.SECONDS);
            assertTrue(workersStopped, "重试工作线程未结束，不进行并发清理");
        }
    }

    private ErrorCode attemptRetry(OutboxEvent event,
            RetryOutboxEventRequest request, CountDownLatch start) throws InterruptedException {
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("启动信号超时");
        try {
            retries.retryDeadEvent(userId, UUID.fromString(event.getId()), request);
            return null;
        } catch (BusinessException exception) {
            return exception.getErrorCode();
        }
    }

    private OutboxEvent createPending() {
        long waitlist = ThreadLocalRandom.current().nextLong(1_000_000_000_000L, 9_000_000_000_000L);
        String key = "WAITLIST_SUCCESS:" + waitlist;
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class, key));
        fixtureKeys.add(key);
        new TransactionTemplate(transactions).executeWithoutResult(
                status -> writer.recordWaitlistSuccess(userId, waitlist, 9001L, "摄影活动"));
        String id = jdbc.queryForObject("SELECT id FROM outbox_event WHERE dedup_key=?", String.class, key);
        return events.selectById(id);
    }

    /** 只准备事件类型与状态，用于扫描和管理入口的隔离测试 */
    private OutboxEvent createRoutingFixture(
            OutboxEventType type,
            OutboxEventStatus status,
            OutboxPublishStatus publishStatus
    ) {
        var event = new OutboxEvent();
        event.setId(UUID.randomUUID().toString());
        event.setEventType(type);
        event.setDedupKey("OUTBOX_ROUTING_IT:" + event.getId());
        event.setPayload("{\"sessionId\":100}");
        event.setStatus(status);
        event.setRetryCount(0);
        event.setNextRetryAt(utc(START));
        event.setCreatedAt(utc(START));
        event.setUpdatedAt(utc(START));
        event.setPublishStatus(publishStatus);
        if (publishStatus == OutboxPublishStatus.READY) {
            event.setNextPublishAt(utc(START));
        } else if (publishStatus == OutboxPublishStatus.DEAD) {
            event.setPublishAttemptCount(5L);
            event.setPublishLastError("PublishAttemptLimitReached");
        }
        assertEquals(1, events.insert(event));
        fixtureKeys.add(event.getDedupKey());
        return event;
    }

    private long waitlistId(OutboxEvent event) {
        return Long.parseLong(event.getDedupKey().substring("WAITLIST_SUCCESS:".length()));
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("SELECT * FROM outbox_event WHERE id=?", id);
    }

    private int notificationCount(OutboxEvent event) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notification WHERE dedup_key=?", Integer.class, event.getDedupKey());
    }

    @AfterEach
    void cleanupAndVerifyOnlyOwnedFixtures() {
        assertTrue(workersStopped, "线程未结束，保留测试记录供排查，不与后台写入竞争删除");
        for (String id : fixtureRetryIds) {
            jdbc.update("DELETE FROM outbox_event_retry_log WHERE id=? AND operator_id=?", id, userId);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event_retry_log WHERE id=?", Integer.class, id));
        }
        for (String key : fixtureKeys) {
            jdbc.update("DELETE FROM notification WHERE dedup_key=? AND user_id=?", key, userId);
            jdbc.update("DELETE FROM outbox_event WHERE dedup_key=?", key);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class, key));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notification WHERE dedup_key=?", Integer.class, key));
        }
        for (Long id : fixtureUsers) {
            jdbc.update("DELETE FROM app_user WHERE id=?", id);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?", Integer.class, id));
        }
    }

    private static LocalDateTime utc(Instant instant) { return LocalDateTime.ofInstant(instant, ZoneOffset.UTC); }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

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
