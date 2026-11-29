package com.localhub.reservation.integration;

import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.messaging.config.WaitlistAllocationRouting;
import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.job.OutboxPublicationJob;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.mapper.OutboxTaskStatusMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.outbox.service.OutboxEventProcessingService;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.user.domain.SystemRole;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.DirectMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 从真实取消接口走到候补转正和站内通知，不投递正式队列 */
@Tag("integration")
@Timeout(30)
@ActiveProfiles("local")
@DirtiesContext
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.messaging.rabbitmq.enabled=true",
        "localhub.messaging.rabbitmq.allocation-consumer.enabled=true",
        "localhub.waitlist.capacity-events.enabled=true",
        "localhub.outbox.publication.enabled=true",
        "localhub.outbox.publication.interval-ms=3600000",
        "spring.rabbitmq.listener.direct.auto-startup=false",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"
})
class ReservationCapacityEventIT {
    private static final String QUEUE = "localhub.test.cancel-allocation." + UUID.randomUUID();
    private static final String EXCHANGE = QUEUE + ".exchange";
    private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenIssuer tokens;
    @Autowired private Clock clock;
    @Autowired private AmqpAdmin admin;
    @Autowired private RabbitListenerEndpointRegistry listeners;
    @Autowired private OutboxPublicationJob publicationJob;
    @Autowired private OutboxEventProcessingService notificationProcessor;
    @Autowired private OutboxTaskStatusMapper taskStatus;
    @Autowired private WaitlistAllocationRouting routing;
    @Autowired private JsonMapper json;
    @Autowired private TaskScheduler scheduler;
    @MockitoBean private TokenRevocationService tokenRevocationService;
    @MockitoSpyBean private OutboxEventMapper events;
    @MockitoSpyBean private RabbitTemplate rabbit;
    @MockitoSpyBean private OutboxEventService outboxEvents;
    @MockitoSpyBean private WaitlistAllocationService allocation;
    @Value("${localhub.messaging.rabbitmq.allocation-consumer.consumers-per-queue:1}")
    private int configuredConsumers;

    private Long ownerId;
    private Long waitingUserId;
    private Long categoryId;
    private Long venueId;
    private Long activityId;
    private Long sessionId;
    private Long orderId;
    private Long waitingId;
    private boolean declaredTestTopology;

    @BeforeEach
    void createOccupiedSession() {
        String suffix = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        ownerId = insertUser("cancel-owner-" + suffix, "预约取消者");
        categoryId = insert("INSERT INTO activity_category(name) VALUES (?)", "取消链路分类-" + suffix);
        venueId = insert("""
                INSERT INTO venue(name, city, address, contact_phone)
                VALUES (?, '测试城市', '测试路1号', '10000000000')
                """, "取消链路场馆-" + suffix);
        activityId = insert("""
                INSERT INTO activity(category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '测试', '测试', 'PUBLISHED', ?)
                """, categoryId, venueId, ownerId, "取消链路活动-" + suffix, now);
        sessionId = insertSession(now, 0);
        orderId = insertConfirmedReservation(sessionId, now);
    }

    @Test
    void cancellationShouldPublishAllocateAndNotifyExactlyOnce() throws Exception {
        addWaitingUser();
        var container = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationListener"));
        assertArrayEquals(routing.queueNames(), container.getQueueNames());
        assertEquals(AcknowledgeMode.MANUAL, container.getAcknowledgeMode());
        assertFalse(container.isRunning());
        container.setQueueNames(QUEUE);
        declaredTestTopology = true;
        admin.declareExchange(new DirectExchange(EXCHANGE));
        assertEquals(QUEUE, admin.declareQueue(QueueBuilder.durable(QUEUE).quorum().build()));
        admin.declareBinding(new Binding(QUEUE, Binding.DestinationType.QUEUE, EXCHANGE, "allocation", null));

        cancel().andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
        assertEquals(1, remainingCapacity());
        assertEquals("WAITING", waitingState());
        assertEquals(1, eventCount(capacityKey()));
        String eventId = eventId(capacityKey());
        OutboxEvent registered = events.selectById(eventId);
        assertEquals(OutboxPublishStatus.READY, registered.getPublishStatus());
        assertEquals(OutboxEventStatus.PENDING, registered.getStatus());
        assertNotNull(registered.getNextPublishAt(), "READY 事件必须有可领取时间");
        assertEquals(registered.getCreatedAt(), registered.getNextPublishAt());

        cancel().andExpect(status().isConflict());
        assertEquals(1, eventCount(capacityKey()));
        assertEquals(1, remainingCapacity());

        publishToTestQueue(eventId);
        assertEquals(OutboxPublishStatus.CONFIRMED, events.selectById(eventId).getPublishStatus());
        assertEquals(1, admin.getQueueInfo(QUEUE).getMessageCount());

        CountDownLatch delivered = new CountDownLatch(1);
        container.setAfterReceivePostProcessors(message -> {
            delivered.countDown();
            return message;
        });
        container.start();
        assertTrue(delivered.await(8, TimeUnit.SECONDS), "消息未到达隔离监听器");
        container.stop(); // 等正在处理的消息完成；未确认的消息会回到测试队列

        assertNull(rabbit.receive(QUEUE, 1000));
        assertEquals(OutboxEventStatus.DONE, events.selectById(eventId).getStatus());
        assertEquals("SUCCESS", waitingState());
        assertEquals(0, remainingCapacity());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND user_id=? AND status='CONFIRMED'
                """, Integer.class, sessionId, waitingUserId));
        assertEquals(1, eventCount(notificationKey()));
        String noticeEventId = eventId(notificationKey());
        var claim = notificationProcessor.claim(noticeEventId);
        assertNotNull(claim);
        assertTrue(notificationProcessor.processOne(claim));
        assertNull(notificationProcessor.claim(noticeEventId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE dedup_key=? AND user_id=?",
                Integer.class, notificationKey(), waitingUserId));
    }

    @Test
    void administratorRecoversBrokerDeadLetterOnceEvenWithLateDelivery() throws Exception {
        addWaitingUser();
        cancel().andExpect(status().isOk());
        String eventId = eventId(capacityKey());
        jdbc.update("UPDATE app_user SET system_role='ADMIN' WHERE id=?", ownerId);
        long authVersion = jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, ownerId);
        String bearer = "Bearer " + tokens.issueAccessToken(ownerId, SystemRole.ADMIN, authVersion).getTokenValue();
        var publishRequest = new RetryOutboxEventRequest(UUID.randomUUID(), "已排查");
        var recoverRequest = new RetryOutboxEventRequest(UUID.randomUUID(), publishRequest.reason());
        long pendingBefore = confirmedPendingCount();

        var main = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationListener"));
        var archiver = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationDeadLetterListener"));
        String dlx = QUEUE + ".dlx";
        String dlq = QUEUE + ".dlq";
        var allocationTarget = AopTestUtils.<WaitlistAllocationService>getUltimateTargetObject(allocation);
        declaredTestTopology = true;
        try {
            admin.declareExchange(new DirectExchange(EXCHANGE));
            admin.declareExchange(new DirectExchange(dlx));
            admin.declareQueue(QueueBuilder.durable(dlq).quorum().build());
            admin.declareBinding(new Binding(dlq, Binding.DestinationType.QUEUE, dlx, "failed", null));
            admin.declareQueue(QueueBuilder.durable(QUEUE).quorum()
                    .deadLetterExchange(dlx).deadLetterRoutingKey("failed").withArgument("x-delivery-limit", 1)
                    .build());
            admin.declareBinding(new Binding(QUEUE, Binding.DestinationType.QUEUE, EXCHANGE, "allocation", null));
            main.setQueueNames(QUEUE);
            archiver.setQueueNames(dlq);
            jdbc.update("UPDATE outbox_event SET publish_status='DEAD' WHERE id=?", eventId);
            mvc.perform(post("/api/admin/outbox-events/publications/{eventId}/retry", eventId)
                            .header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(publishRequest)))
                    .andExpect(status().isOk());
            doThrow(new CannotAcquireLockException("模拟持续锁冲突")).when(allocationTarget).allocateOne(sessionId);

            publishToTestQueue(eventId);
            assertEquals(pendingBefore + 1, confirmedPendingCount());
            archiver.start();
            main.start();
            awaitCondition(() -> queryCount("""
                    SELECT COUNT(*) FROM waitlist_allocation_failure
                    WHERE event_id=? AND dead_lettered_at IS NOT NULL AND broker_reason='delivery_limit'
                        AND failure_code='DATABASE_LOCK'
                    """, eventId) == 1, "Broker 死信未完成归档");
            main.stop();
            archiver.stop();
            recover(eventId, bearer, publishRequest).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value("该请求ID已被其他重试操作使用"));

            // 留下另一位候补和另一个名额，让重复分配可以被测试直接观察到。
            jdbc.update("UPDATE activity_session SET capacity=2, remaining_capacity=2 WHERE id=?", sessionId);
            long nextWaiting = insert("""
                    INSERT INTO waitlist_entry(user_id, session_id, status) VALUES (?, ?, 'WAITING')
                    """, ownerId, sessionId);
            var recoveryStarted = new CountDownLatch(1);
            var resumeRecovery = new CountDownLatch(1);
            var lateDelivered = new CountDownLatch(1);
            var calls = new AtomicInteger();
            doAnswer(invocation -> {
                calls.incrementAndGet();
                recoveryStarted.countDown();
                assertTrue(resumeRecovery.await(8, TimeUnit.SECONDS));
                return invocation.callRealMethod();
            }).when(allocationTarget).allocateOne(sessionId);

            try (var pool = Executors.newSingleThreadExecutor()) {
                var response = pool.submit(() -> recover(eventId, bearer, recoverRequest));
                try {
                    assertTrue(recoveryStarted.await(8, TimeUnit.SECONDS));
                    main.setAfterReceivePostProcessors(message -> {
                        lateDelivered.countDown();
                        return message;
                    });
                    main.start();
                    rabbit.send(EXCHANGE, "allocation", MessageBuilder.withBody(json.writeValueAsBytes(
                                    new WaitlistAllocationMessage(eventId, sessionId)))
                            .setMessageId(eventId).build());
                    assertTrue(lateDelivered.await(8, TimeUnit.SECONDS));
                    assertEquals(OutboxEventStatus.PENDING, events.selectById(eventId).getStatus());
                } finally {
                    resumeRecovery.countDown();
                }
                response.get(8, TimeUnit.SECONDS).andExpect(status().isOk());
            }
            main.stop();
            recover(eventId, bearer, recoverRequest).andExpect(status().isOk());
            recover(eventId, bearer, new RetryOutboxEventRequest(UUID.randomUUID(), "再次复核"))
                    .andExpect(status().isConflict());

            var event = events.selectById(eventId);
            assertEquals(OutboxEventStatus.DONE, event.getStatus());
            assertEquals(OutboxPublishStatus.CONFIRMED, event.getPublishStatus());
            assertEquals(pendingBefore, confirmedPendingCount());
            assertEquals(1, calls.get());
            assertEquals("SUCCESS", waitingState());
            assertEquals("WAITING", jdbc.queryForObject(
                    "SELECT status FROM waitlist_entry WHERE id=?", String.class, nextWaiting));
            assertEquals(1, remainingCapacity());
            assertEquals(1, eventCount(notificationKey()));
            assertEquals(1, queryCount("""
                    SELECT COUNT(*) FROM outbox_event_retry_log WHERE id=? AND event_id=? AND operator_id=?
                        AND action='DEAD_LETTER_RECOVERY' AND previous_retry_count=1
                        AND previous_error LIKE '%DATABASE_LOCK%delivery_limit%'
                    """, recoverRequest.requestId().toString(), eventId, ownerId));
        } finally {
            main.stop();
            archiver.stop();
            archiver.setQueueNames(RabbitMqTopologyConfiguration.ALLOCATION_DEAD_LETTER_QUEUE);
            admin.deleteQueue(dlq);
            admin.deleteExchange(dlx);
            jdbc.update("DELETE FROM outbox_event_retry_log WHERE event_id=?", eventId);
            jdbc.update("DELETE FROM waitlist_allocation_failure WHERE event_id=?", eventId);
        }
    }

    private ResultActions recover(String eventId, String bearer, RetryOutboxEventRequest request) throws Exception {
        return mvc.perform(post("/api/admin/waitlist-failures/{eventId}/recover", eventId)
                .header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request)));
    }

    private long confirmedPendingCount() {
        var snapshot = taskStatus.selectConsumptionStatus();
        return snapshot == null ? 0 : snapshot.pendingCount();
    }

    private void publishToTestQueue(String eventId) {
        // 只限制本轮扫描和投递目标，领取、发送确认和回写走正式代码
        doReturn(List.of(eventId)).when(events).selectPublishCandidateIds(eq(TYPE), any(), anyInt());
        doAnswer(invocation -> {
            rabbit.send(EXCHANGE, "allocation", invocation.getArgument(2), invocation.getArgument(3));
            return null;
        }).when(rabbit).send(eq(RabbitMqTopologyConfiguration.EVENTS_EXCHANGE),
                eq(routing.routingKeyForSession(sessionId)), any(Message.class), any(CorrelationData.class));
        publicationJob.run();
    }

    @Test
    void cancellationWithoutWaitingUserShouldOnlyRestoreCapacity() throws Exception {
        cancel().andExpect(status().isOk());
        assertEquals("CANCELLED", orderState());
        assertEquals(1, remainingCapacity());
        assertEquals(0, eventCount(capacityKey()));
    }

    @Test
    void outboxInsertFailureShouldRollBackCancellationAndCapacityRelease() throws Exception {
        addWaitingUser();
        doReturn(0).when(events).insert(argThat((OutboxEvent event) -> capacityKey().equals(event.getDedupKey())));

        cancel().andExpect(status().isInternalServerError());

        assertEquals("CONFIRMED", orderState());
        assertEquals(0, remainingCapacity());
        assertEquals("WAITING", waitingState());
        assertEquals(0, eventCount(capacityKey()));
    }

    @Test
    @Timeout(90)
    void compareOneAndThreeConsumersUsingRealAllocations() throws InterruptedException {
        // 先预热两个模式；三队列必须能同时进入监听器，不用速度差猜测并发是否生效
        consumeBatch(1, 12, false);
        consumeBatch(3, 12, true);

        List<Long> serial = new ArrayList<>();
        List<Long> parallel = new ArrayList<>();
        int batchSize = 60;
        for (int round = 0; round < 3; round++) {
            if (round % 2 == 0) {
                serial.add(consumeBatch(1, batchSize, false));
                parallel.add(consumeBatch(3, batchSize, false));
            } else {
                parallel.add(consumeBatch(3, batchSize, false));
                serial.add(consumeBatch(1, batchSize, false));
            }
        }
        reportThroughput(1, batchSize, serial);
        reportThroughput(3, batchSize, parallel);
    }

    @Test
    @Timeout(90)
    void compareOneAndTwoConsumersOnTheSameShard() throws InterruptedException {
        consumeBatch(3, 1, 6, false, 1);
        consumeBatch(3, 2, 6, true, 1);
        List<Long> one = new ArrayList<>();
        List<Long> two = new ArrayList<>();
        int batchSize = 30;
        for (int round = 0; round < 3; round++) {
            if (round % 2 == 0) {
                one.add(consumeBatch(3, 1, batchSize, false, 1));
                two.add(consumeBatch(3, 2, batchSize, false, 1));
            } else {
                two.add(consumeBatch(3, 2, batchSize, false, 1));
                one.add(consumeBatch(3, 1, batchSize, false, 1));
            }
        }
        reportThroughput("same-shard", 1, batchSize, one);
        reportThroughput("same-shard", 2, batchSize, two);
    }

    @Test
    @Timeout(70)
    void measureCancellationToAllocationWithTwoPublicationIntervals() throws Exception {
        var container = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationListener"));
        container.setQueueNames(QUEUE);
        int timingConsumers = 2;
        container.setConsumersPerQueue(timingConsumers);
        declaredTestTopology = true;
        admin.declareExchange(new DirectExchange(EXCHANGE));
        assertEquals(QUEUE, admin.declareQueue(QueueBuilder.durable(QUEUE).quorum().build()));
        admin.declareBinding(new Binding(QUEUE, Binding.DestinationType.QUEUE, EXCHANGE, "allocation", null));
        waitingUserId = insertUser("timing-waiting-" + UUID.randomUUID(), "转正计时候补者");
        var active = new AtomicReference<CancellationTiming>();
        observeCancellationTiming(active, container);
        container.start();
        awaitCondition(() -> admin.getQueueInfo(QUEUE).getConsumerCount() == timingConsumers,
                "计时前消费者未全部订阅");

        // 预热一次，再分别在每个周期的五个相位发出请求
        measureCancellationSample(active, 500, 50);
        for (long interval : List.of(5000L, 500L)) {
            List<CancellationTiming> samples = new ArrayList<>();
            for (int phase : List.of(10, 30, 50, 70, 90)) {
                samples.add(measureCancellationSample(active, interval, phase));
            }
            reportCancellationTiming(interval, samples);
        }
    }

    private void observeCancellationTiming(
            AtomicReference<CancellationTiming> active,
            DirectMessageListenerContainer container
    ) {
        // 在代理内部的 spy 上装探针，注册探针时不触发 MANDATORY 事务检查
        OutboxEventService outboxTarget = AopTestUtils.getUltimateTargetObject(outboxEvents);
        WaitlistAllocationService allocationTarget = AopTestUtils.getUltimateTargetObject(allocation);
        doAnswer(invocation -> {
            var sample = active.get();
            if (sample != null && sample.orderId == (long) invocation.getArgument(0)) {
                markAfterCommit(sample.cancelCommitted);
            }
            return invocation.callRealMethod();
        }).when(outboxTarget).recordWaitlistCapacityAvailable(anyLong(), anyLong());
        doAnswer(invocation -> {
            var sample = active.get();
            if (sample != null && sample.sessionId == (long) invocation.getArgument(0)) {
                markAfterCommit(sample.allocationCommitted);
            }
            return invocation.callRealMethod();
        }).when(allocationTarget).allocateOne(anyLong());

        // 只给发布 Job 看本次测试的 READY 事件，避免消费本地其他数据
        doAnswer(invocation -> {
            var sample = active.get();
            if (sample == null) return List.of();
            long scanStart = System.nanoTime();
            var ids = jdbc.queryForList("""
                    SELECT id FROM outbox_event WHERE dedup_key=? AND publish_status='READY' AND next_publish_at<=?
                    """, String.class, sample.capacityKey(), invocation.getArgument(1));
            if (!ids.isEmpty()) sample.scan.compareAndSet(0, scanStart);
            return ids;
        }).when(events).selectPublishCandidateIds(eq(TYPE), any(), anyInt());
        doAnswer(invocation -> {
            var sample = active.get();
            assertNotNull(sample);
            sample.send.compareAndSet(0, System.nanoTime());
            rabbit.send(EXCHANGE, "allocation", invocation.getArgument(2), invocation.getArgument(3));
            return null;
        }).when(rabbit).send(eq(RabbitMqTopologyConfiguration.EVENTS_EXCHANGE),
                anyString(), any(Message.class), any(CorrelationData.class));
        container.setAfterReceivePostProcessors(message -> {
            var sample = active.get();
            if (sample != null) sample.delivery.compareAndSet(0, System.nanoTime());
            return message;
        });
    }

    private CancellationTiming measureCancellationSample(
            AtomicReference<CancellationTiming> active,
            long intervalMs,
            int phase
    ) throws Exception {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        long targetSessionId = insertSession(now, 0);
        long targetOrderId = insertConfirmedReservation(targetSessionId, now);
        long targetWaitingId = insert("""
                INSERT INTO waitlist_entry(user_id, session_id, status, joined_at) VALUES (?, ?, 'WAITING', ?)
                """, waitingUserId, targetSessionId, now.minusMinutes(5));
        var sample = new CancellationTiming(targetSessionId, targetOrderId);
        active.set(sample);
        // 独立固定延迟触发，复用正式 Job，但不改变应用的定时配置
        var future = scheduler.scheduleWithFixedDelay(publicationJob::run,
                Instant.now().plusMillis(intervalMs), Duration.ofMillis(intervalMs));
        try {
            Thread.sleep(intervalMs * phase / 100);
            cancel(targetOrderId).andExpect(status().isOk());
            awaitCondition(() -> sample.allocationCommitted.get() > 0
                    && queryCount("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=? AND publish_status='CONFIRMED' AND status='DONE'",
                            sample.capacityKey()) == 1, "事件未完成发布和转正");
            assertEquals("SUCCESS", jdbc.queryForObject("SELECT status FROM waitlist_entry WHERE id=?", String.class, targetWaitingId));
            assertEquals(1, queryCount("SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND status='CONFIRMED'",
                    targetSessionId));
            assertEquals(1, eventCount("WAITLIST_SUCCESS:" + targetWaitingId));
            assertTrue(sample.cancelCommitted.get() > 0, "未记录取消提交时间");
            assertTrue(sample.send.get() >= sample.scan.get() && sample.scan.get() > 0);
            assertTrue(sample.delivery.get() >= sample.send.get());
            assertTrue(sample.allocationCommitted.get() >= sample.delivery.get());
            return sample;
        } finally {
            future.cancel(false);
            active.set(null);
            jdbc.update("DELETE FROM outbox_event WHERE dedup_key IN (?, ?)", sample.capacityKey(), "WAITLIST_SUCCESS:" + targetWaitingId);
            jdbc.update("DELETE FROM waitlist_entry WHERE session_id=?", targetSessionId);
            jdbc.update("DELETE FROM reservation_order WHERE session_id=?", targetSessionId);
            jdbc.update("DELETE FROM activity_session WHERE id=?", targetSessionId);
        }
    }

    private static void markAfterCommit(AtomicLong timestamp) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                timestamp.compareAndSet(0, System.nanoTime());
            }
        });
    }

    private static void reportCancellationTiming(long interval, List<CancellationTiming> samples) {
        for (var sample : samples) {
            System.out.printf(Locale.ROOT,
                    "WAITLIST_E2E intervalMs=%d waitForScan=%.1f scanToSend=%.1f sendToDelivery=%.1f deliveryToCommit=%.1f total=%.1f%n",
                    interval, millis(sample.scan.get() - sample.cancelCommitted.get()),
                    millis(sample.send.get() - sample.scan.get()), millis(sample.delivery.get() - sample.send.get()),
                    millis(sample.allocationCommitted.get() - sample.delivery.get()),
                    millis(sample.allocationCommitted.get() - sample.cancelCommitted.get()));
        }
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static final class CancellationTiming {
        private final long sessionId;
        private final long orderId;
        private final AtomicLong cancelCommitted = new AtomicLong();
        private final AtomicLong scan = new AtomicLong();
        private final AtomicLong send = new AtomicLong();
        private final AtomicLong delivery = new AtomicLong();
        private final AtomicLong allocationCommitted = new AtomicLong();

        private CancellationTiming(long sessionId, long orderId) {
            this.sessionId = sessionId;
            this.orderId = orderId;
        }

        private String capacityKey() {
            return TYPE.getDatabaseValue() + ":" + orderId;
        }
    }

    /** 预装真实消息，从启动监听器计时到所有不同事件的事务已提交 */
    private long consumeBatch(int partitions, int batchSize, boolean verifyOverlap) throws InterruptedException {
        return consumeBatch(partitions, 1, batchSize, verifyOverlap, -1);
    }

    private long consumeBatch(
            int partitions,
            int consumersPerQueue,
            int batchSize,
            boolean verifyOverlap,
            int targetShard
    ) throws InterruptedException {
        UUID runId = UUID.randomUUID();
        String prefix = "localhub.test.allocation-throughput." + runId;
        String dedupPrefix = "PARTITION_IT:" + runId + ":";
        var partitionRouting = new WaitlistAllocationRouting(partitions);
        List<String> queues = new ArrayList<>();
        List<AllocationFixture> fixtures = new ArrayList<>();
        List<Long> extraSessions = new ArrayList<>();
        var container = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationListener"));
        try {
            admin.declareExchange(new DirectExchange(prefix));
            for (int partition = 0; partition < partitions; partition++) {
                String queue = prefix + "." + partition;
                queues.add(queue);
                assertEquals(queue, admin.declareQueue(QueueBuilder.durable(queue).quorum().build()));
                admin.declareBinding(new Binding(queue, Binding.DestinationType.QUEUE,
                        prefix, partitionRouting.routingKey(partition), null));
            }
            int[] expectedDepths = new int[partitions];
            for (int i = 0; i < batchSize; i++) {
                long testSessionId = insertSession(LocalDateTime.now(clock).withNano(0), 1);
                while (targetShard >= 0 && Math.floorMod(testSessionId, partitions) != targetShard) {
                    extraSessions.add(testSessionId);
                    testSessionId = insertSession(LocalDateTime.now(clock).withNano(0), 1);
                }
                AllocationFixture fixture = createAllocationFixture(dedupPrefix, fixtures, testSessionId);
                enqueueFixture(prefix, partitionRouting, fixture);
                expectedDepths[Math.floorMod(fixture.sessionId(), partitions)]++;
            }
            // 同一事件再投一次，必须保持一条预约、一条成功通知事件
            AllocationFixture duplicate = fixtures.getFirst();
            enqueueFixture(prefix, partitionRouting, duplicate);
            expectedDepths[Math.floorMod(duplicate.sessionId(), partitions)]++;
            awaitCondition(() -> {
                for (int i = 0; i < queues.size(); i++) {
                    var info = admin.getQueueInfo(queues.get(i));
                    if (info == null || info.getMessageCount() != expectedDepths[i]) return false;
                }
                return true;
            }, "测试消息未全部入队");

            extraSessions.forEach(id -> jdbc.update("DELETE FROM activity_session WHERE id=?", id));
            extraSessions.clear();
            container.setQueueNames(queues.toArray(String[]::new));
            container.setConsumersPerQueue(consumersPerQueue);
            int expectedOverlap = targetShard < 0 ? partitions : consumersPerQueue;
            CountDownLatch consumersEntered = new CountDownLatch(expectedOverlap);
            CountDownLatch deliveries = new CountDownLatch(batchSize + 1);
            Set<String> enteredConsumers = ConcurrentHashMap.newKeySet();
            AtomicInteger overlaps = new AtomicInteger();
            container.setAfterReceivePostProcessors(message -> {
                deliveries.countDown();
                // 按消费者标识会合，同一队列的两个消费者也能分别计数
                if (verifyOverlap && enteredConsumers.add(message.getMessageProperties().getConsumerTag())) {
                    consumersEntered.countDown();
                    try {
                        if (consumersEntered.await(5, TimeUnit.SECONDS)) {
                            overlaps.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                return message;
            });

            long start = System.nanoTime();
            container.start();
            awaitCondition(() -> queryCount("""
                    SELECT COUNT(*) FROM outbox_event WHERE status='DONE' AND dedup_key LIKE ?
                    """, dedupPrefix + "%") == batchSize, "候补消息未全部处理完成");
            long elapsed = System.nanoTime() - start;
            assertTrue(deliveries.await(5, TimeUnit.SECONDS), "重复投递未到达监听器");
            container.stop();
            if (verifyOverlap) assertEquals(expectedOverlap, overlaps.get(), "消费者未并行进入监听器");
            for (String queue : queues) assertNull(rabbit.receive(queue), "仍有未确认的消息: " + queue);
            assertEquals(batchSize, queryCount("SELECT COUNT(*) FROM waitlist_entry WHERE status='SUCCESS' AND user_id=?",
                    ownerId));
            assertEquals(batchSize, queryCount("""
                    SELECT COUNT(*) FROM reservation_order WHERE status='CONFIRMED' AND user_id=? AND session_id<>?
                    """, ownerId, sessionId));
            assertEquals(0, queryCount("""
                    SELECT COUNT(*) FROM activity_session WHERE activity_id=? AND id<>? AND remaining_capacity<>0
                    """, activityId, sessionId));
            for (AllocationFixture fixture : fixtures) {
                assertEquals(1, eventCount("WAITLIST_SUCCESS:" + fixture.waitingId()));
            }
            return elapsed;
        } finally {
            container.stop();
            container.setAfterReceivePostProcessors();
            queues.forEach(admin::deleteQueue);
            admin.deleteExchange(prefix);
            extraSessions.forEach(id -> jdbc.update("DELETE FROM activity_session WHERE id=?", id));
            for (AllocationFixture fixture : fixtures) {
                jdbc.update("DELETE FROM outbox_event WHERE id=? OR dedup_key=?",
                        fixture.eventId(), "WAITLIST_SUCCESS:" + fixture.waitingId());
                jdbc.update("DELETE FROM waitlist_entry WHERE session_id=?", fixture.sessionId());
                jdbc.update("DELETE FROM reservation_order WHERE session_id=?", fixture.sessionId());
                jdbc.update("DELETE FROM activity_session WHERE id=?", fixture.sessionId());
            }
        }
    }

    private AllocationFixture createAllocationFixture(String prefix, List<AllocationFixture> fixtures, long id) {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        String eventId = UUID.randomUUID().toString();
        long waitId = insert("""
                INSERT INTO waitlist_entry(user_id, session_id, status, joined_at)
                VALUES (?, ?, 'WAITING', ?)
                """, ownerId, id, now.minusMinutes(5));
        AllocationFixture fixture = new AllocationFixture(id, waitId, eventId);
        fixtures.add(fixture);
        jdbc.update("""
                INSERT INTO outbox_event(id, event_type, dedup_key, payload, status, next_retry_at,
                                         publish_status, publish_attempt_count, created_at, updated_at)
                VALUES (?, 'WAITLIST_CAPACITY_AVAILABLE', ?, ?, 'PENDING', UTC_TIMESTAMP(3),
                        'CONFIRMED', 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """, eventId, prefix + eventId, json.writeValueAsString(new WaitlistCapacityAvailablePayload(id)));
        return fixture;
    }

    private void enqueueFixture(String exchange, WaitlistAllocationRouting partitionRouting, AllocationFixture fixture) {
        Message message = MessageBuilder.withBody(json.writeValueAsBytes(
                        new WaitlistAllocationMessage(fixture.eventId(), fixture.sessionId())))
                .setContentType("application/json")
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(fixture.eventId())
                .build();
        rabbit.send(exchange, partitionRouting.routingKeyForSession(fixture.sessionId()), message);
    }

    private int queryCount(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private static void awaitCondition(BooleanSupplier condition, String message)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }

    private static void reportThroughput(int consumers, int batchSize, List<Long> samples) {
        reportThroughput("balanced", consumers, batchSize, samples);
    }

    private static void reportThroughput(String workload, int consumers, int batchSize, List<Long> samples) {
        long median = samples.stream().sorted().toList().get(1);
        System.out.printf(Locale.ROOT, "WAITLIST_BENCH workload=%s activeConsumers=%d uniqueEvents=%d samplesMs=%s medianMs=%.1f eventsPerSecond=%.1f%n",
                workload, consumers, batchSize, samples.stream().map(TimeUnit.NANOSECONDS::toMillis).toList(),
                median / 1_000_000.0, batchSize * 1_000_000_000.0 / median);
    }

    private record AllocationFixture(long sessionId, long waitingId, String eventId) { }

    private ResultActions cancel() throws Exception {
        return cancel(orderId);
    }

    private ResultActions cancel(long targetOrderId) throws Exception {
        return mvc.perform(post("/api/reservations/{id}/cancel", targetOrderId).header(
                HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issueAccessToken(ownerId, SystemRole.USER, 0L).getTokenValue()
        ));
    }

    private long insertSession(LocalDateTime now, int remaining) {
        return insert("""
                INSERT INTO activity_session(activity_id, start_time, end_time, booking_start_time, booking_end_time,
                                             capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, 1, ?, 'SCHEDULED')
                """, activityId, now.plusDays(2), now.plusDays(2).plusHours(1), now.minusDays(1), now.plusDays(1), remaining);
    }

    private long insertConfirmedReservation(long targetSessionId, LocalDateTime now) {
        return insert("""
                INSERT INTO reservation_order(user_id, session_id, status, reserved_at, created_at, updated_at)
                VALUES (?, ?, 'CONFIRMED', ?, ?, ?)
                """, ownerId, targetSessionId, now, now, now);
    }

    private void addWaitingUser() {
        waitingUserId = insertUser("cancel-waiting-" + UUID.randomUUID(), "排队候补者");
        waitingId = insert("""
                INSERT INTO waitlist_entry(user_id, session_id, status, joined_at) VALUES (?, ?, 'WAITING', ?)
                """, waitingUserId, sessionId, LocalDateTime.now(clock).minusMinutes(5));
    }

    private long insertUser(String email, String name) {
        return insert("""
                INSERT INTO app_user(email, password_hash, display_name, system_role, status)
                VALUES (?, 'fixture-not-for-login', ?, 'USER', 'ENABLED')
                """, email + "@example.com", name + UUID.randomUUID().toString().substring(0, 8));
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

    private int remainingCapacity() {
        return jdbc.queryForObject("SELECT remaining_capacity FROM activity_session WHERE id=?", Integer.class, sessionId);
    }

    private String orderState() {
        return jdbc.queryForObject("SELECT status FROM reservation_order WHERE id=?", String.class, orderId);
    }

    private String waitingState() {
        return jdbc.queryForObject("SELECT status FROM waitlist_entry WHERE id=?", String.class, waitingId);
    }

    private String capacityKey() { return TYPE.getDatabaseValue() + ":" + orderId; }

    private String notificationKey() { return "WAITLIST_SUCCESS:" + waitingId; }

    private String eventId(String key) {
        return jdbc.queryForObject("SELECT id FROM outbox_event WHERE dedup_key=?", String.class, key);
    }

    private int eventCount(String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class, key);
    }

    @AfterEach
    void removeOnlyTestFixtures() {
        var container = assertInstanceOf(DirectMessageListenerContainer.class,
                listeners.getListenerContainer("waitlistAllocationListener"));
        container.stop();
        container.setAfterReceivePostProcessors();
        container.setQueueNames(routing.queueNames());
        container.setConsumersPerQueue(configuredConsumers);
        if (declaredTestTopology) {
            admin.deleteQueue(QUEUE);
            admin.deleteExchange(EXCHANGE);
        }
        if (waitingId != null) {
            jdbc.update("DELETE FROM notification WHERE dedup_key=?", notificationKey());
            jdbc.update("DELETE FROM outbox_event WHERE dedup_key=?", notificationKey());
        }
        if (orderId != null) jdbc.update("DELETE FROM outbox_event WHERE dedup_key=?", capacityKey());
        if (sessionId != null) {
            jdbc.update("DELETE FROM waitlist_entry WHERE session_id=?", sessionId);
            jdbc.update("DELETE FROM reservation_order WHERE session_id=?", sessionId);
            jdbc.update("DELETE FROM activity_session WHERE id=?", sessionId);
        }
        if (activityId != null) jdbc.update("DELETE FROM activity WHERE id=?", activityId);
        if (venueId != null) jdbc.update("DELETE FROM venue WHERE id=?", venueId);
        if (categoryId != null) jdbc.update("DELETE FROM activity_category WHERE id=?", categoryId);
        if (waitingUserId != null) jdbc.update("DELETE FROM app_user WHERE id=?", waitingUserId);
        if (ownerId != null) jdbc.update("DELETE FROM app_user WHERE id=?", ownerId);
    }
}
