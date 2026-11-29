package com.localhub.waitlist.integration;


import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxEventProcessingService;
import com.localhub.outbox.service.OutboxEventFailureService;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.job.WaitlistAllocationJob;
import com.localhub.waitlist.service.WaitlistAllocationService;
import com.localhub.waitlist.service.WaitlistAllocationMessageService;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
/**
 * 使用真实MySQL验证候补转正、拒绝条件、事务回滚和并发安全
 *
 * <p>不为测试本身开启事务，确保检查的是业务Service实际提交或回滚后的数据
 */
@Tag("integration")
@ActiveProfiles("local")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false",
                "localhub.outbox.publication.enabled=false",
                "localhub.messaging.rabbitmq.enabled=false"
        }
)
public class WaitlistAllocationIT {

    private final JdbcTemplate jdbcTemplate;
    private final WaitlistAllocationService allocationService;
    private final Clock clock;

    // 默认执行真实SQL，仅在回滚用例中替换特定操作来注入失败
    @MockitoSpyBean
    private WaitlistEntryMapper waitlistEntryMapper;

    @MockitoSpyBean
    private ReservationOrderMapper reservationOrderMapper;

    @MockitoSpyBean
    private OutboxEventMapper outboxEventMapper;

    @MockitoSpyBean
    private NotificationMapper notificationMapper;

    @Autowired
    private OutboxEventProcessingService eventProcessor;

    @Autowired
    private OutboxEventFailureService failureService;

    @Autowired
    private WaitlistAllocationMessageService messageService;

    @Autowired
    private WaitlistAllocationFailureService deadLetters;

    // 测试活动的创建者和第一名候补用户
    private Long userId;

    // 保存新增测试数据的ID，供测试结束后清理
    private Long laterUserId;
    private Long categoryId;
    private Long venueId;
    private Long activityId;
    private Long sessionId;
    private final List<Long> additionalSessionIds = new ArrayList<>();
    private final List<UUID> allocationSignalIds = new ArrayList<>();

    /**
     * 注入测试需要的真实依赖
     *
     * @param jdbcTemplate 数据库操作工具
     * @param allocationService 候补转正服务
     * @param clock 与业务代码使用同一时间来源
     */
    @Autowired
    public WaitlistAllocationIT(
            JdbcTemplate jdbcTemplate,
            WaitlistAllocationService allocationService,
            Clock clock) {

        this.jdbcTemplate = jdbcTemplate;
        this.allocationService = allocationService;
        this.clock = clock;
    }

    /**
     * 每个测试开始前，创建本次使用的用户
     */
    @BeforeEach
    void setup() {
        // 随机生成邮箱，避免违反邮箱不能重复的唯一约束
        String email = "allocation-it-"
                + UUID.randomUUID()
                + "@example.com";

        userId = insertAndReturnId(
                """
                        INSERT INTO app_user
                            (email, password_hash, display_name, system_role, status)
                        VALUES(?, 'integration-test-password', '候补测试用户', 'USER', 'ENABLED')
                        """,
                email
        );
    }

    @Test
    @DisplayName("能插入测试用户并从真实数据库读取")
    void shouldPrepareAndReadTestUser() {
        // 检查数据库确实返回了主键
        assertNotNull(userId);
        assertTrue(userId > 0);

        // 根据主键查询刚创建的用户
        String displayName = jdbcTemplate.queryForObject(
                "SELECT display_name FROM app_user WHERE id = ?",
                String.class,
                userId
        );

        assertEquals("候补测试用户", displayName);
    }

    @Test
    @DisplayName("一个名额、两名候补时，只转正最早加入的人")
    void allocateOne_shouldPromoteOnlyFirstWaitingUser() {
        // userId 已经由@BeforeEach创建
        prepareBookableSession();

        // 创建第二名用户
        laterUserId = insertAndReturnId(
                """
                INSERT INTO app_user
                    (email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password',
                        '后加入的用户', 'USER', 'ENABLED')
                """,
                "allocation-later-" + UUID.randomUUID() + "@example.com"
        );

        LocalDateTime now = LocalDateTime.now(clock).withNano(0);

        String waitingSql = """
            INSERT INTO waitlist_entry
                (user_id, session_id, status, joined_at)
            VALUES (?, ?, 'WAITING', ?)
            """;

        // 故意先插入后加入的人：ID较小，但候补时间较晚
        long laterEntryId = insertAndReturnId(
                waitingSql,
                laterUserId,
                sessionId,
                now.minusMinutes(5)
        );

        // 后插入先加入的人：ID较大，但候补时间较早
        long firstEntryId = insertAndReturnId(
                waitingSql,
                userId,
                sessionId,
                now.minusMinutes(10)
        );

        // 执行一次真实转正
        boolean allocated = allocationService.allocateOne(sessionId);

        // 检查返回结果
        assertTrue(allocated);

        // 检查名额已经从1变为0
        Integer remainingCapacity = jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?",
                Integer.class,
                sessionId
        );
        assertEquals(0, remainingCapacity);

        // 检查当前场次只创建了一条预约订单
        Long orderCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reservation_order WHERE session_id = ?",
                Long.class,
                sessionId
        );
        assertEquals(1L, orderCount);

        // 检查队首候补已成功
        String firstStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?",
                String.class,
                firstEntryId
        );
        assertEquals("SUCCESS", firstStatus);

        // 取得候补关联的订单ID
        Long orderId = jdbcTemplate.queryForObject(
                "SELECT reservation_order_id FROM waitlist_entry WHERE id = ?",
                Long.class,
                firstEntryId
        );
        assertNotNull(orderId);

        // 检查成功处理时间已经写入
        LocalDateTime processedAt = jdbcTemplate.queryForObject(
                "SELECT processed_at FROM waitlist_entry WHERE id = ?",
                LocalDateTime.class,
                firstEntryId
        );
        assertNotNull(processedAt);

        // 检查关联订单确实属于队首用户和当前场次，且已经确认
        Long matchedOrders = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM reservation_order
                WHERE id = ?
                  AND user_id = ?
                  AND session_id = ?
                  AND status = 'CONFIRMED'
                """,
                Long.class,
                orderId,
                userId,
                sessionId
        );
        assertEquals(1L, matchedOrders);

        // 转正只登记事件，通知由后台生成，事件与订单一起提交
        assertEquals(1L, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM outbox_event
                WHERE event_type = 'WAITLIST_SUCCESS' AND status = 'PENDING'
                  AND JSON_EXTRACT(payload, '$.userId') = ?
                  AND JSON_EXTRACT(payload, '$.orderId') = ?
                  AND dedup_key = ?
                """, Long.class, userId, orderId, "WAITLIST_SUCCESS:" + firstEntryId));
        assertEquals(0L, countNotificationsForEntry(laterEntryId));

        // 第二个人仍然等待，没有被错误地转正
        String laterStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?",
                String.class,
                laterEntryId
        );
        assertEquals("WAITING", laterStatus);

        Long laterOrderId = jdbcTemplate.queryForObject(
                "SELECT reservation_order_id FROM waitlist_entry WHERE id = ?",
                Long.class,
                laterEntryId
        );
        assertNull(laterOrderId);
    }

    @Test
    @DisplayName("候选场次查询不因多人候补而重复，并遵守数量和游标条件")
    void allocationQuery_shouldReturnDistinctSessionsAndRespectCursor() {
        prepareBookableSession();
        createLaterUser();
        LocalDateTime now = LocalDateTime.now(clock);
        createWaitingEntry(userId, now.minusMinutes(10));
        createWaitingEntry(laterUserId, now.minusMinutes(5));

        // 从本次场次之前扫描，不依赖数据库已有的其他活动或场次
        var sessionIds = waitlistEntryMapper.selectSessionIdsForAllocation(sessionId - 1, now, 20);
        assertEquals(1L, sessionIds.stream().filter(sessionId::equals).count());
        assertEquals(List.of(sessionId),
                waitlistEntryMapper.selectSessionIdsForAllocation(sessionId - 1, now, 1));
        assertFalse(waitlistEntryMapper.selectSessionIdsForAllocation(sessionId, now, 20)
                .contains(sessionId));
        assertStoredState(1, 0L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void allocationSkipsInvalidHeadAndPromotesTheNextUser(boolean disabled) {
        prepareBookableSession();
        createLaterUser();
        var now = LocalDateTime.now(clock);
        long first = createWaitingEntry(userId, now.minusMinutes(10));
        long second = createWaitingEntry(laterUserId, now.minusMinutes(5));
        if (disabled) {
            jdbcTemplate.update("UPDATE app_user SET status='DISABLED' WHERE id=?", userId);
        } else {
            jdbcTemplate.update("UPDATE activity_session SET capacity=2 WHERE id=?", sessionId);
            jdbcTemplate.update("""
                    INSERT INTO reservation_order (user_id, session_id, status)
                    VALUES (?, ?, 'CONFIRMED')
                    """, userId, sessionId);
        }

        assertTrue(allocationService.allocateOne(sessionId));

        assertEquals("FAILED", jdbcTemplate.queryForObject("SELECT status FROM waitlist_entry WHERE id=?", String.class, first));
        assertEquals(disabled ? "账号已禁用，无法候补转正" : "已有有效预约，候补自动终止",
                jdbcTemplate.queryForObject("SELECT failure_reason FROM waitlist_entry WHERE id=?", String.class, first));
        assertEquals("SUCCESS", jdbcTemplate.queryForObject("SELECT status FROM waitlist_entry WHERE id=?", String.class, second));
        assertStoredState(0, disabled ? 1L : 2L);
    }

    @Test
    void ordinaryScansExcludeHotSessionsUntilModeReturnsToOrdinary() {
        prepareBookableSession();
        var now = LocalDateTime.now(clock);
        createWaitingEntry(userId, now.minusMinutes(10));
        jdbcTemplate.update("INSERT INTO hot_session_control(session_id, phase) VALUES (?, 'PAUSED')", sessionId);
        try {
            assertFalse(waitlistEntryMapper.selectSessionIdsForAllocation(sessionId - 1, now, 20).contains(sessionId));
            var afterStart = now.plusDays(1);
            assertFalse(waitlistEntryMapper.selectSessionIdsNeedingSettlement(sessionId - 1, afterStart, 20).contains(sessionId));

            jdbcTemplate.update("UPDATE hot_session_control SET phase='DISABLED' WHERE session_id=?", sessionId);
            assertTrue(waitlistEntryMapper.selectSessionIdsForAllocation(sessionId - 1, now, 20).contains(sessionId));
            assertTrue(waitlistEntryMapper.selectSessionIdsNeedingSettlement(sessionId - 1, afterStart, 20).contains(sessionId));
        } finally {
            jdbcTemplate.update("DELETE FROM hot_session_control WHERE session_id=?", sessionId);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMPTY_QUEUE", "NO_CAPACITY", "BEFORE_BOOKING", "DEADLINE",
            "DRAFT_ACTIVITY", "CANCELLED_ACTIVITY", "CANCELLING_SESSION", "CANCELLED_SESSION"})
    @DisplayName("候选查询排除无候补、无名额、时间无效和状态无效的场次")
    void allocationQuery_shouldExcludeIneligibleSessions(String scenario) {
        prepareBookableSession();
        LocalDateTime now = LocalDateTime.now(clock);
        if (!"EMPTY_QUEUE".equals(scenario)) {
            createWaitingEntry(userId, now.minusMinutes(10));
        }
        switch (scenario) {
            case "EMPTY_QUEUE" -> { }
            case "NO_CAPACITY" -> jdbcTemplate.update(
                    "UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);
            case "BEFORE_BOOKING" -> jdbcTemplate.update(
                    "UPDATE activity_session SET booking_start_time = ? WHERE id = ?",
                    now.plusHours(1), sessionId);
            case "DEADLINE" -> jdbcTemplate.update(
                    "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                    now.minusMinutes(1), sessionId);
            case "DRAFT_ACTIVITY" -> jdbcTemplate.update(
                    "UPDATE activity SET status = 'DRAFT' WHERE id = ?", activityId);
            case "CANCELLED_ACTIVITY" -> jdbcTemplate.update(
                    "UPDATE activity SET status = 'CANCELLED' WHERE id = ?", activityId);
            case "CANCELLING_SESSION" -> jdbcTemplate.update(
                    "UPDATE activity_session SET status = 'CANCELLING' WHERE id = ?", sessionId);
            case "CANCELLED_SESSION" -> jdbcTemplate.update(
                    "UPDATE activity_session SET status = 'CANCELLED' WHERE id = ?", sessionId);
            default -> throw new IllegalArgumentException("未知测试场景: " + scenario);
        }

        assertFalse(waitlistEntryMapper.selectSessionIdsForAllocation(sessionId - 1, now, 20)
                .contains(sessionId));
    }

    @Test
    @DisplayName("没有候补时不扣名额、不创建订单")
    void allocateOne_shouldDoNothing_whenNoWaitingEntry() {
        prepareBookableSession();

        assertFalse(allocationService.allocateOne(sessionId));

        assertStoredState(1, 0L);
    }

    @Test
    @DisplayName("没有名额时保留候补，不创建订单")
    void allocateOne_shouldDoNothing_whenNoCapacity() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        jdbcTemplate.update("UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?", sessionId);

        assertFalse(allocationService.allocateOne(sessionId));

        assertStoredState(0, 0L);
        assertStillWaiting(entryId);
    }

    @Test
    @DisplayName("数据库仍为WAITING但预约已截止时不能转正")
    void allocateOne_shouldRejectExpiredWaitingEntry() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        jdbcTemplate.update("UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                LocalDateTime.now(clock).minusMinutes(1), sessionId);

        assertFalse(allocationService.allocateOne(sessionId));

        assertStoredState(1, 0L);
        assertStillWaiting(entryId);
    }

    @Test
    @DisplayName("重复调用不会重复创建订单或重复扣减名额")
    void allocateOne_shouldBeSafeToRepeat() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));

        assertTrue(allocationService.allocateOne(sessionId));
        assertFalse(allocationService.allocateOne(sessionId));

        assertStoredState(0, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, entryId));
        assertEquals(1L, countNotificationsForEntry(entryId));
    }

    @Test
    @DisplayName("事件未写入时回滚名额、订单和候补成功状态")
    void allocateOne_shouldRollback_whenOutboxInsertReturnsZero() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        doAnswer(invocation -> {
            // 事件步骤执行前，前三步确实已经写入当前事务
            assertStoredState(0, 1L);
            assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                    "SELECT status FROM waitlist_entry WHERE id = ?", String.class, entryId));
            return 0;
        }).when(outboxEventMapper).insert(any(OutboxEvent.class));

        var failure = assertThrows(BusinessException.class,
                () -> allocationService.allocateOne(sessionId));

        assertEquals(ErrorCode.INTERNAL_SERVER_ERROR, failure.getErrorCode());
        assertStoredState(1, 0L);
        assertStillWaiting(entryId);
        assertEquals(0L, countNotificationsForEntry(entryId));
    }

    @Test
    @DisplayName("事件已经写入后抛出异常时，四项数据库变更全部回滚")
    void allocateOne_shouldRollbackOutboxTogetherWithReservation() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        doAnswer(invocation -> {
            OutboxEvent event = invocation.getArgument(0);
            // 使用同一事务中的JdbcTemplate真实写入，随后注入失败来验证回滚
            assertEquals(1, jdbcTemplate.update("""
                    INSERT INTO outbox_event
                        (id, event_type, dedup_key, payload, status, retry_count,
                         next_retry_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, event.getId(), event.getEventType().getDatabaseValue(),
                    event.getDedupKey(), event.getPayload(), event.getStatus().getDatabaseValue(),
                    event.getRetryCount(), event.getNextRetryAt(), event.getCreatedAt(), event.getUpdatedAt()));
            assertStoredState(0, 1L);
            assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                    "SELECT status FROM waitlist_entry WHERE id = ?", String.class, entryId));
            assertEquals(1L, countNotificationsForEntry(entryId));
            throw new DataIntegrityViolationException("测试注入的事件写入后异常");
        }).when(outboxEventMapper).insert(any(OutboxEvent.class));

        assertThrows(DataIntegrityViolationException.class,
                () -> allocationService.allocateOne(sessionId));

        assertStoredState(1, 0L);
        assertStillWaiting(entryId);
        assertEquals(0L, countNotificationsForEntry(entryId));
    }

    @Test
    @DisplayName("候补时间相同时按ID稳定选择队首")
    void allocateOne_shouldUseIdAsTieBreaker() {
        prepareBookableSession();
        createLaterUser();
        LocalDateTime joinedAt = LocalDateTime.now(clock).withNano(0).minusMinutes(10);
        long firstEntryId = createWaitingEntry(userId, joinedAt);
        long laterEntryId = createWaitingEntry(laterUserId, joinedAt);

        assertTrue(firstEntryId < laterEntryId);
        assertTrue(allocationService.allocateOne(sessionId));

        assertStoredState(0, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, firstEntryId));
        assertStillWaiting(laterEntryId);
    }

    @Test
    @DisplayName("多个名额时每次最多转正一人，后续调用可以继续处理")
    void allocateOne_shouldPromoteAtMostOnePerCall() {
        prepareBookableSession();
        createLaterUser();
        jdbcTemplate.update("UPDATE activity_session SET capacity = 2, remaining_capacity = 2 WHERE id = ?",
                sessionId);
        long firstEntryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        long laterEntryId = createWaitingEntry(laterUserId, LocalDateTime.now(clock).minusMinutes(5));

        assertTrue(allocationService.allocateOne(sessionId));
        assertStoredState(1, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, firstEntryId));
        assertStillWaiting(laterEntryId);

        assertTrue(allocationService.allocateOne(sessionId));
        assertFalse(allocationService.allocateOne(sessionId));
        assertStoredState(0, 2L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, laterEntryId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void messageService_shouldDeduplicateSequentialAndConcurrentDeliveries(boolean concurrent) throws Exception {
        prepareBookableSession();
        createLaterUser();
        jdbcTemplate.update("UPDATE activity_session SET capacity=2, remaining_capacity=2 WHERE id=?", sessionId);
        long first = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        long later = createWaitingEntry(laterUserId, LocalDateTime.now(clock).minusMinutes(5));
        UUID signal = createAllocationSignal();

        if (concurrent) {
            handleSameSignalConcurrently(signal);
        } else {
            messageService.handle(signal, sessionId);
            messageService.handle(signal, sessionId);
        }

        assertStoredState(1, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id=?", String.class, first));
        assertStillWaiting(later);
        assertEquals(1L, countSuccessEventsForEntry(first));
        assertEquals(0L, countSuccessEventsForEntry(later));
        assertSignalState(signal, OutboxEventStatus.DONE);
    }

    @Test
    void messageService_shouldRollBackAllocationAndNotificationWhenCompletionWriteFails() {
        prepareBookableSession();
        long waiting = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        UUID signal = createAllocationSignal();
        // 只替换原信号的完成写入，前面的分配与通知登记仍执行真实 SQL
        doReturn(0).when(outboxEventMapper).markDone(eq(signal.toString()), any());

        assertThrows(IllegalStateException.class, () -> messageService.handle(signal, sessionId));

        assertStoredState(1, 0L);
        assertStillWaiting(waiting);
        assertEquals(0L, countSuccessEventsForEntry(waiting));
        assertSignalState(signal, OutboxEventStatus.PENDING);
    }

    @Test
    void messageService_shouldCompleteSignalWithoutCreatingAnOrderWhenNoCapacityRemains() {
        prepareBookableSession();
        jdbcTemplate.update("UPDATE activity_session SET remaining_capacity=0 WHERE id=?", sessionId);
        long waiting = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        UUID signal = createAllocationSignal();

        messageService.handle(signal, sessionId);

        assertStoredState(0, 0L);
        assertStillWaiting(waiting);
        assertSignalState(signal, OutboxEventStatus.DONE);
    }

    @Test
    void messageService_shouldRejectASessionThatDoesNotMatchTheStoredEvent() {
        prepareBookableSession();
        long waiting = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        UUID signal = createAllocationSignal();
        long otherSession = createAdditionalSession();

        assertThrows(IllegalArgumentException.class, () -> messageService.handle(signal, otherSession));

        assertStoredState(1, 0L);
        assertStillWaiting(waiting);
        assertSignalState(signal, OutboxEventStatus.PENDING);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryRejectsInFlightOrMismatchedDelivery(boolean archivedMismatch) {
        prepareBookableSession();
        long waiting = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        var signal = createConfirmedSignal();
        var request = new RetryOutboxEventRequest(UUID.randomUUID(), "核对归档");
        saveRecoveryEvidence(signal, archivedMismatch ? "SESSION_MISMATCH" : "PROCESSING_ERROR",
                archivedMismatch ? LocalDateTime.now(clock) : null);

        var conflict = assertThrows(BusinessException.class,
                () -> deadLetters.recoverDeadLetteredEvent(userId, signal, request));
        assertEquals(ErrorCode.CONFLICT, conflict.getErrorCode());
        assertTrue(conflict.getMessage().contains("尚未确认进入可恢复的消费死信"));
        assertEquals(0, recoveryAuditCount(request));
        assertEquals(OutboxEventStatus.PENDING, outboxEventMapper.selectById(signal.toString()).getStatus());
        assertStillWaiting(waiting);
        assertStoredState(1, 0L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryCanCompleteWithoutAllocationWhenWindowClosedOrHot(boolean hot) {
        prepareBookableSession();
        var now = LocalDateTime.now(clock);
        long waiting = createWaitingEntry(userId, now.minusMinutes(10));
        var signal = createConfirmedSignal();
        var request = new RetryOutboxEventRequest(UUID.randomUUID(), "复核候补");
        saveRecoveryEvidence(signal, "DATABASE_LOCK", now.minusSeconds(3));
        saveRecoveryEvidence(signal, null, now.minusSeconds(2));
        saveRecoveryEvidence(signal, "SESSION_MISMATCH", now.minusSeconds(1));
        if (hot) {
            jdbcTemplate.update("INSERT INTO hot_session_control(session_id, phase) VALUES (?, 'READY')", sessionId);
        } else {
            jdbcTemplate.update("UPDATE activity_session SET booking_end_time=? WHERE id=?", now.minusMinutes(1), sessionId);
        }

        try {
            deadLetters.recoverDeadLetteredEvent(userId, signal, request);

            var event = outboxEventMapper.selectById(signal.toString());
            assertEquals(OutboxEventStatus.DONE, event.getStatus());
            assertEquals(OutboxPublishStatus.CONFIRMED, event.getPublishStatus());
            assertEquals(1, recoveryAuditCount(request));
            var audit = jdbcTemplate.queryForMap(
                    "SELECT previous_retry_count, previous_error FROM outbox_event_retry_log WHERE id=?",
                    request.requestId().toString());
            assertEquals(2, audit.get("previous_retry_count"));
            assertTrue(audit.get("previous_error").toString().contains("failureCode=UNKNOWN"));
            assertStillWaiting(waiting);
            assertStoredState(1, 0L);
        } finally {
            if (hot) jdbcTemplate.update("DELETE FROM hot_session_control WHERE session_id=?", sessionId);
        }
    }

    @Test
    void recoveryRollsBackAuditAndCapacityWhenAllocationThrows() {
        prepareBookableSession();
        var now = LocalDateTime.now(clock);
        long waiting = createWaitingEntry(userId, now.minusMinutes(10));
        var signal = createConfirmedSignal();
        var request = new RetryOutboxEventRequest(UUID.randomUUID(), "复核候补");
        saveRecoveryEvidence(signal, "PROCESSING_ERROR", now);
        doThrow(new DataIntegrityViolationException("模拟建单失败"))
                .when(reservationOrderMapper).insert(any(ReservationOrder.class));

        assertThrows(DataIntegrityViolationException.class,
                () -> deadLetters.recoverDeadLetteredEvent(userId, signal, request));

        assertEquals(0, recoveryAuditCount(request));
        assertEquals(OutboxEventStatus.PENDING, outboxEventMapper.selectById(signal.toString()).getStatus());
        assertStillWaiting(waiting);
        assertStoredState(1, 0L);
        assertEquals(0L, countSuccessEventsForEntry(waiting));
    }

    private UUID createConfirmedSignal() {
        UUID signal = createAllocationSignal();
        jdbcTemplate.update("""
                UPDATE outbox_event SET publish_status='CONFIRMED', publish_attempt_id=NULL, publish_lease_until=NULL
                WHERE id=?
                """, signal.toString());
        return signal;
    }

    private void saveRecoveryEvidence(UUID event, String failureCode, LocalDateTime archivedAt) {
        String key = UUID.randomUUID().toString().replace("-", "") + event.toString().replace("-", "");
        jdbcTemplate.update("""
                INSERT INTO waitlist_allocation_failure(failure_key, event_id, failure_code, broker_reason, dead_lettered_at)
                VALUES (?, ?, ?, 'delivery_limit', ?)
                """, key, event.toString(), failureCode, archivedAt);
    }

    private int recoveryAuditCount(RetryOutboxEventRequest request) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_event_retry_log WHERE id=?",
                Integer.class, request.requestId().toString());
    }

    private void handleSameSignalConcurrently(UUID signal) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> delivery = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("等待并发测试开始信号超时");
                }
                messageService.handle(signal, sessionId);
                return null;
            };
            Future<Void> first = pool.submit(delivery);
            Future<Void> second = pool.submit(delivery);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private UUID createAllocationSignal() {
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
        OutboxEvent event = new OutboxEvent();
        event.setId(id.toString());
        event.setEventType(OutboxEventType.WAITLIST_CAPACITY_AVAILABLE);
        event.setDedupKey("WAITLIST_MESSAGE_IT:" + id);
        event.setPayload("{\"sessionId\":" + sessionId + "}");
        event.setStatus(OutboxEventStatus.PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(now.plusDays(1));
        event.setCreatedAt(now);
        event.setUpdatedAt(now);
        // 模拟消息已到达，但发布 Job 尚未把 Broker 确认回写到数据库
        event.setPublishStatus(OutboxPublishStatus.PUBLISHING);
        event.setPublishAttemptId(UUID.randomUUID().toString());
        event.setPublishAttemptCount(1L);
        event.setPublishLeaseUntil(now.plusDays(1));
        assertEquals(1, outboxEventMapper.insert(event));
        allocationSignalIds.add(id);
        return id;
    }

    private void assertSignalState(UUID signal, OutboxEventStatus expected) {
        OutboxEvent saved = outboxEventMapper.selectById(signal.toString());
        assertEquals(expected, saved.getStatus());
        assertEquals(OutboxPublishStatus.PUBLISHING, saved.getPublishStatus());
        assertEquals(1L, saved.getPublishAttemptCount());
        if (expected == OutboxEventStatus.DONE) {
            assertNotNull(saved.getProcessedAt());
        } else {
            assertNull(saved.getProcessedAt());
        }
    }

    private long countSuccessEventsForEntry(long entryId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Long.class, "WAITLIST_SUCCESS:" + entryId);
    }

    @Test
    @DisplayName("候补更新失败时回滚已经扣减的名额和已经插入的订单")
    void allocateOne_shouldRollback_whenMarkSuccessFails() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));

        doAnswer(invocation -> {
            // 在事务内部确认前两步已经真实执行，避免把未执行误当成回滚成功
            assertStoredState(0, 1L);
            return 0;
        }).when(waitlistEntryMapper).markSuccess(
                eq(entryId), eq(sessionId), anyLong(), any(LocalDateTime.class));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> allocationService.allocateOne(sessionId));

        // 此时业务调用已结束，再从事务外读取数据库
        assertEquals(ErrorCode.CONFLICT, exception.getErrorCode());
        assertStoredState(1, 0L);
        assertStillWaiting(entryId);
    }

    @Test
    @DisplayName("订单插入异常时回滚已经扣减的名额并保留候补")
    void allocateOne_shouldRollback_whenOrderInsertFails() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));

        doAnswer(invocation -> {
            assertStoredState(0, 0L);
            throw new DataIntegrityViolationException("测试注入的订单插入异常");
        }).when(reservationOrderMapper).insert(any(ReservationOrder.class));

        assertThrows(DataIntegrityViolationException.class,
                () -> allocationService.allocateOne(sessionId));

        assertStoredState(1, 0L);
        assertStillWaiting(entryId);
    }

    @Test
    @DisplayName("同场次两个并发转正请求只能使用一次名额")
    void allocateOne_shouldAllocateOnlyOnceUnderConcurrency() throws Exception {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> attempt = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("等待并发测试开始信号超时");
                }
                return allocationService.allocateOne(sessionId);
            };
            Future<Boolean> first = pool.submit(attempt);
            Future<Boolean> second = pool.submit(attempt);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            int succeeded = (first.get(10, TimeUnit.SECONDS) ? 1 : 0)
                    + (second.get(10, TimeUnit.SECONDS) ? 1 : 0);

            assertEquals(1, succeeded);
            assertStoredState(0, 1L);
            assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                    "SELECT status FROM waitlist_entry WHERE id = ?", String.class, entryId));
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    @DisplayName("真实转正跨轮处理21个场次，后续场次不饥饿，重建任务不会重复下单")
    void allocationJob_shouldContinueLaterSessionsAndSurviveRestart() {
        prepareBookableSession();
        LocalDateTime now = LocalDateTime.now(clock);
        createWaitingEntry(userId, now.minusMinutes(10));
        List<Long> ownedSessions = new ArrayList<>();
        ownedSessions.add(sessionId);
        for (int index = 0; index < 20; index++) {
            long nextSessionId = createAdditionalSession();
            createWaitingEntry(userId, nextSessionId, now.minusMinutes(10));
            ownedSessions.add(nextSessionId);
        }

        // 只给Job本次测试拥有的ID，避免扫描和修改测试库中其他人的活动
        // 候选SQL本身由本类的独立查询用例验证，转正Service仍执行真实事务和SQL
        WaitlistEntryMapper candidates = mock(WaitlistEntryMapper.class);
        List<Long> firstBatch = List.copyOf(ownedSessions.subList(0, 20));
        when(candidates.selectSessionIdsForAllocation(eq(0L), any(LocalDateTime.class), eq(20)))
                .thenReturn(firstBatch);
        when(candidates.selectSessionIdsForAllocation(
                eq(firstBatch.getLast()), any(LocalDateTime.class), eq(20)))
                .thenReturn(List.of(ownedSessions.getLast()));
        WaitlistAllocationJob job = new WaitlistAllocationJob(candidates, allocationService, clock);

        job.run();
        assertActivityStoredState(1, 20L, 1L);

        job.run();
        assertActivityStoredState(0, 21L, 0L);

        // 新实例丢失内存游标后重新扫描已经处理的场次，数据库状态仍保证幂等
        new WaitlistAllocationJob(candidates, allocationService, clock).run();
        assertActivityStoredState(0, 21L, 0L);
    }

    @Test
    @DisplayName("一个场次转正失败全部回滚，下一场次仍独立提交成功")
    void allocationJob_shouldCommitOtherSessionAfterOneSessionRollsBack() {
        prepareBookableSession();
        LocalDateTime now = LocalDateTime.now(clock);
        long firstEntryId = createWaitingEntry(userId, now.minusMinutes(10));
        long nextSessionId = createAdditionalSession();
        long nextEntryId = createWaitingEntry(userId, nextSessionId, now.minusMinutes(10));

        doAnswer(invocation -> {
            assertStoredState(0, 1L);
            return 0;
        }).when(waitlistEntryMapper).markSuccess(
                eq(firstEntryId), eq(sessionId), anyLong(), any(LocalDateTime.class));
        WaitlistEntryMapper candidates = mock(WaitlistEntryMapper.class);
        when(candidates.selectSessionIdsForAllocation(eq(0L), any(LocalDateTime.class), eq(20)))
                .thenReturn(List.of(sessionId, nextSessionId));

        new WaitlistAllocationJob(candidates, allocationService, clock).run();

        assertStoredState(1, 0L);
        assertStillWaiting(firstEntryId);
        assertActivityStoredState(1, 1L, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id = ?", String.class, nextEntryId));
    }

    /**
     * 在同一测试活动下创建额外场次，并立即记录ID以便中途失败也能清理
     */
    private long createAdditionalSession() {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        long id = insertAndReturnId("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time,
                     booking_end_time, capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, 1, 1, 'SCHEDULED')
                """, activityId, now.plusDays(2), now.plusDays(2).plusHours(2),
                now.minusDays(1), now.plusDays(1));
        additionalSessionIds.add(id);
        return id;
    }

    /**
     * 汇总范围始终限定在本次创建的活动，不读取其他活动的数据作为断言依据
     */
    private void assertActivityStoredState(int remaining, long orders, long waiting) {
        assertEquals(remaining, jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(remaining_capacity), 0)
                FROM activity_session WHERE activity_id = ?
                """, Integer.class, activityId));
        assertEquals(orders, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM reservation_order r
                INNER JOIN activity_session s ON s.id = r.session_id
                WHERE s.activity_id = ?
                """, Long.class, activityId));
        assertEquals(waiting, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM waitlist_entry w
                INNER JOIN activity_session s ON s.id = w.session_id
                WHERE s.activity_id = ? AND w.status = 'WAITING'
                """, Long.class, activityId));
    }

    /**
     * 创建第二名用户并保存ID，失败用例和并发用例也能按ID清理
     */
    private void createLaterUser() {
        laterUserId = insertAndReturnId("""
                INSERT INTO app_user(email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', '后加入的用户', 'USER', 'ENABLED')
                """, "allocation-later-" + UUID.randomUUID() + "@example.com");
    }

    /**
     * 在当前测试场次准备一条等待记录
     *
     * @param ownerId 候补用户ID
     * @param joinedAt 明确指定的加入时间
     * @return 候补ID
     */
    private long createWaitingEntry(Long ownerId, LocalDateTime joinedAt) {
        return createWaitingEntry(ownerId, sessionId, joinedAt);
    }

    /**
     * 为本次测试创建的指定场次准备候补
     */
    private long createWaitingEntry(Long ownerId, Long targetSessionId, LocalDateTime joinedAt) {
        return insertAndReturnId("""
                INSERT INTO waitlist_entry(user_id, session_id, status, joined_at)
                VALUES (?, ?, 'WAITING', ?)
                """, ownerId, targetSessionId, joinedAt);
    }

    /**
     * 直接读取当前连接中的名额和订单，既可在业务事务内也可在事务结束后检查
     */
    private void assertStoredState(int remaining, long orders) {
        assertEquals(remaining, jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?", Integer.class, sessionId));
        assertEquals(orders, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reservation_order WHERE session_id = ?", Long.class, sessionId));
    }

    /**
     * 验证失败或暂不可分配时保留原资格，而不是误写为业务失败或成功
     */
    private void assertStillWaiting(long entryId) {
        assertEquals(1L, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM waitlist_entry
                WHERE id = ? AND status = 'WAITING'
                  AND reservation_order_id IS NULL
                  AND processed_at IS NULL AND failure_reason IS NULL
                """, Long.class, entryId));
    }

    @Test
    @DisplayName("通知处理失败不撤销已提交的转正，失败结果在独立事务中保存")
    void notificationFailure_shouldKeepCommittedReservationAndAllowRetry() {
        prepareBookableSession();
        long entryId = createWaitingEntry(userId, LocalDateTime.now(clock).minusMinutes(10));
        assertTrue(allocationService.allocateOne(sessionId));
        String key = "WAITLIST_SUCCESS:" + entryId;
        String eventId = jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_event WHERE dedup_key=?", String.class, key);
        doAnswer(invocation -> 0).when(notificationMapper).insert(any(Notification.class));

        var claim = eventProcessor.claim(eventId);
        assertNotNull(claim);
        RuntimeException failure = assertThrows(BusinessException.class, () -> eventProcessor.processOne(claim));
        assertTrue(failureService.recordFailure(claim, failure));
        assertStoredState(0, 1L);
        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM waitlist_entry WHERE id=?", String.class, entryId));
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_event WHERE id=?", String.class, eventId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE id=?", Integer.class, eventId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE dedup_key=?", Integer.class, key));
    }

    /** 查询当前测试候补对应的事件，标识由本测试新建的候补ID确定 */
    private long countNotificationsForEntry(long entryId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE dedup_key = ?",
                Long.class, "WAITLIST_SUCCESS:" + entryId);
    }

    /**
     * 按外键依赖的反方向，清理本次测试创建的数据
     */
    @AfterEach
    void tearDown() {
        for (UUID id : allocationSignalIds) {
            jdbcTemplate.update("DELETE FROM outbox_event_retry_log WHERE event_id=?", id.toString());
            jdbcTemplate.update("DELETE FROM waitlist_allocation_failure WHERE event_id=?", id.toString());
            assertEquals(1, jdbcTemplate.update("DELETE FROM outbox_event WHERE id=?", id.toString()));
        }
        for (Long additionalSessionId : additionalSessionIds) {
            deleteSessionTestData(additionalSessionId);
        }
        if (sessionId != null) {
            deleteSessionTestData(sessionId);
        }

        if (activityId != null) {
            jdbcTemplate.update(
                    "DELETE FROM activity WHERE id = ?",
                    activityId
            );
        }

        if (venueId != null) {
            jdbcTemplate.update(
                    "DELETE FROM venue WHERE id = ?",
                    venueId
            );
        }

        if (categoryId != null) {
            jdbcTemplate.update(
                    "DELETE FROM activity_category WHERE id = ?",
                    categoryId
            );
        }

        if (laterUserId != null) {
            jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", laterUserId);
            jdbcTemplate.update(
                    "DELETE FROM app_user WHERE id = ?",
                    laterUserId
            );
            assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?", Integer.class, laterUserId));
        }

        if (userId != null) {
            jdbcTemplate.update("DELETE FROM notification WHERE user_id = ?", userId);
            jdbcTemplate.update(
                    "DELETE FROM app_user WHERE id = ?",
                    userId
            );
            assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?", Integer.class, userId));
        }
    }

    /**
     * 只删除明确记录为本次创建的场次及其依赖数据
     */
    private void deleteSessionTestData(Long ownedSessionId) {
        List<String> ownedKeys = jdbcTemplate.queryForList(
                "SELECT CONCAT('WAITLIST_SUCCESS:', id) FROM waitlist_entry WHERE session_id=?",
                String.class, ownedSessionId);
        jdbcTemplate.update("""
                DELETE FROM outbox_event
                WHERE dedup_key IN (
                    SELECT CONCAT('WAITLIST_SUCCESS:', id)
                    FROM waitlist_entry WHERE session_id = ?)
                """, ownedSessionId);
        jdbcTemplate.update("DELETE FROM waitlist_entry WHERE session_id = ?", ownedSessionId);
        jdbcTemplate.update("DELETE FROM reservation_order WHERE session_id = ?", ownedSessionId);
        jdbcTemplate.update("DELETE FROM activity_session WHERE id = ?", ownedSessionId);
        for (String key : ownedKeys) {
            assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class, key));
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM waitlist_entry WHERE session_id=?", Integer.class, ownedSessionId));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", Integer.class, ownedSessionId));
    }

    /**
     * 准备一个已发布活动及其可预约场次，场次只有一个剩余名额
     */
    private void prepareBookableSession() {
        String suffix = UUID.randomUUID().toString();

        // 去掉纳秒只是让测试时间更整齐，不影响本次业务判断
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);

        // 创建活动依赖的分类
        categoryId = insertAndReturnId(
                """
                INSERT INTO activity_category (name, sort_order, status)
                VALUES (?, 0, 'ENABLED')
                """,
                "转正测试分类-" + suffix
        );

        // 创建活动依赖的场馆
        venueId = insertAndReturnId(
                """
                INSERT INTO venue
                    (name, city, address, contact_phone, status)
                VALUES (?, '测试城市', '测试路1号', '10000000000', 'ENABLED')
                """,
                "转正测试场馆-" + suffix
        );

        // 使用已有的用户、分类、场馆，创建已发布活动
        activityId = insertAndReturnId(
                """
                INSERT INTO activity
                    (category_id, venue_id, creator_id, title,
                     summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '转正测试简介',
                        '仅用于候补转正集成测试', 'PUBLISHED', ?)
                """,
                categoryId,
                venueId,
                userId,
                "转正测试活动-" + suffix,
                now
        );

        // 创建当前允许预约、尚未开始、有一个名额的场次
        sessionId = insertAndReturnId(
                """
                INSERT INTO activity_session
                    (activity_id, start_time, end_time,
                     booking_start_time, booking_end_time,
                     capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, 1, 1, 'SCHEDULED')
                """,
                activityId,
                now.plusDays(2),
                now.plusDays(2).plusHours(2),
                now.minusDays(1),
                now.plusDays(1)
        );
    }


    /**
     * 插入一条记录，并返回数据库生成的主键
     *
     * @param sql        插入SQL
     * @param parameters 按占位符顺序传入的参数
     * @return 数据库生成的主键
     */
    private long insertAndReturnId(String sql, Object... parameters) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement preparedStatement = connection.prepareStatement(
                    sql,
                    Statement.RETURN_GENERATED_KEYS);

            for (int index = 0; index < parameters.length; index++) {
                preparedStatement.setObject(index + 1, parameters[index]);
            }

            return preparedStatement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("测试数据插入后未返回主键");
        }

        return key.longValue();
    }

}
