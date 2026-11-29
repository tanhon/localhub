package com.localhub.messaging.integration;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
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
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 使用真实 RabbitMQ 和 MySQL 验证监听、提交与 ACK 的顺序 */
@Tag("integration")
@Timeout(35)
@ActiveProfiles("local")
@DirtiesContext
@SpringBootTest(properties = {
        "localhub.messaging.rabbitmq.enabled=true",
        "localhub.messaging.rabbitmq.allocation-consumer.enabled=true",
        "spring.rabbitmq.listener.direct.auto-startup=false",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false"
})
class WaitlistAllocationListenerIT {

    private static final String TEST_QUEUE = "localhub.test.allocation-listener." + UUID.randomUUID();
    private static final String TEST_DLX = TEST_QUEUE + ".dlx";
    private static final String TEST_DLQ = TEST_QUEUE + ".dlq";
    private static final long SESSION_ID = 100L;

    @Autowired
    private RabbitListenerEndpointRegistry registry;
    @Autowired
    private AmqpAdmin admin;
    @Autowired
    private RabbitTemplate rabbit;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JsonMapper json;
    @Autowired
    private WaitlistAllocationFailureService failures;
    // 只替换分配方法以控制事务停顿，事件锁、去重、提交和 ACK 都是真实链路
    @MockitoBean
    private WaitlistAllocationService allocation;

    private final LinkedBlockingQueue<Delivery> deliveries = new LinkedBlockingQueue<>();
    private AbstractMessageListenerContainer container;
    private AbstractMessageListenerContainer archiveContainer;
    private boolean topologyStarted;
    private String eventId;

    @BeforeEach
    void prepareIsolatedQueues() {
        container = assertInstanceOf(AbstractMessageListenerContainer.class,
                registry.getListenerContainer("waitlistAllocationListener"));
        archiveContainer = assertInstanceOf(AbstractMessageListenerContainer.class,
                registry.getListenerContainer("waitlistAllocationDeadLetterListener"));
        archiveContainer.setQueueNames(TEST_DLQ);
        container.setQueueNames(TEST_QUEUE);
        assertEquals(AcknowledgeMode.MANUAL, container.getAcknowledgeMode(),
                "手动调用 basicAck/basicReject 时必须关闭容器自动确认");
        container.setPrefetchCount(1);
        container.setAfterReceivePostProcessors(message -> {
            Number count = message.getMessageProperties().getHeader("x-delivery-count");
            deliveries.add(new Delivery(count == null ? 0 : count.intValue(), System.nanoTime()));
            return message;
        });
        topologyStarted = true;
        admin.declareExchange(new DirectExchange(TEST_DLX));
        admin.declareQueue(QueueBuilder.durable(TEST_DLQ).quorum().build());
        admin.declareBinding(new Binding(TEST_DLQ, Binding.DestinationType.QUEUE, TEST_DLX, "failed", null));
        assertEquals(TEST_QUEUE, admin.declareQueue(QueueBuilder.durable(TEST_QUEUE)
                .quorum()
                .deadLetterExchange(TEST_DLX)
                .deadLetterRoutingKey("failed")
                .withArgument("x-delivery-limit", 2)
                .withArgument("x-delayed-retry-type", "failed")
                .withArgument("x-delayed-retry-min", 500)
                .withArgument("x-delayed-retry-max", 500)
                .build()));
        eventId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO outbox_event (
                    id, event_type, dedup_key, payload, status, next_retry_at, publish_status,
                    publish_attempt_id, publish_lease_until, publish_attempt_count, created_at, updated_at
                )
                VALUES (?, 'WAITLIST_CAPACITY_AVAILABLE', ?, ?, 'PENDING',
                    UTC_TIMESTAMP(3) + INTERVAL 1 DAY, 'PUBLISHING', ?,
                    UTC_TIMESTAMP(3) + INTERVAL 1 DAY, 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """, eventId, "LISTENER_IT:" + eventId, "{\"sessionId\":100}", UUID.randomUUID().toString());
    }

    @Test
    void shouldCommitBeforeAckAndAcknowledgeDuplicateWithoutAllocatingAgain() throws Exception {
        var processing = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        when(allocation.allocateOne(SESSION_ID)).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            processing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS), "等待测试放行事务超时");
            return false;
        });
        try {
            send(eventId);
            send(eventId);
            container.start();
            assertTrue(processing.await(8, TimeUnit.SECONDS), "真实消息未到达分配方法");
            assertEquals(0, nextDelivery().failedCount());
            assertEquals("PENDING", status(eventId));
            // 预取为 1：第一条事务未提交时，监听器不能收到第二条。
            assertNull(deliveries.poll(200, TimeUnit.MILLISECONDS));

            release.countDown();
            assertEquals(0, nextDelivery().failedCount());
            container.stop();
            assertEquals("DONE", status(eventId));
            verify(allocation).allocateOne(SESSION_ID);
            verifyNoMoreInteractions(allocation);
            assertEquals("PUBLISHING", jdbc.queryForObject(
                    "SELECT publish_status FROM outbox_event WHERE id=?", String.class, eventId));
            assertNoRemainingMessages();
        } finally {
            release.countDown();
        }
    }

    @Test
    void shouldRetryALockFailureWithBrokerDelayAndCommitOnRedelivery() throws Exception {
        when(allocation.allocateOne(SESSION_ID))
                .thenThrow(new CannotAcquireLockException("模拟一次锁冲突"))
                .thenReturn(false);
        send(eventId);
        container.start();

        Delivery first = nextDelivery();
        Delivery retry = nextDelivery();
        assertEquals(0, first.failedCount());
        assertEquals(1, retry.failedCount());
        assertTrue(retry.nanoTime() - first.nanoTime() >= TimeUnit.MILLISECONDS.toNanos(400),
                "重投应有 Broker 退避，而不是立即循环");
        container.stop();

        assertEquals("DONE", status(eventId));
        verify(allocation, times(2)).allocateOne(SESSION_ID);
        assertEquals(0, archivedCount());
        assertNoRemainingMessages();
    }

    @Test
    void shouldDeadLetterPersistentFailureAtTheBrokerLimit() {
        // 模拟发布已确认，单独观察消费失败不会把发布状态改成 DEAD
        jdbc.update("""
                UPDATE outbox_event
                SET publish_status='CONFIRMED', publish_attempt_id=NULL, publish_lease_until=NULL
                WHERE id=?
                """, eventId);
        when(allocation.allocateOne(SESSION_ID)).thenThrow(new CannotAcquireLockException("持续锁冲突"));
        send(eventId);
        container.start();

        assertDeadLetter("persistent-lock-failure", "delivery_limit", "DATABASE_LOCK", 0, 1, 2);
        assertEquals("PENDING", status(eventId));
        assertEquals("CONFIRMED", jdbc.queryForObject(
                "SELECT publish_status FROM outbox_event WHERE id=?", String.class, eventId));
        verify(allocation, times(3)).allocateOne(SESSION_ID);
    }

    @Test
    void shouldDeadLetterInvalidJsonWithoutRetryingOrCallingBusiness() {
        send(eventId, "{".getBytes(StandardCharsets.UTF_8));
        container.start();

        assertDeadLetter("invalid-json", "rejected", "INVALID_JSON", 0);
        assertEquals("PENDING", status(eventId));
        verifyNoMoreInteractions(allocation);
    }

    @Test
    void shouldDeadLetterSessionMismatchWithoutRetryingOrAllocating() {
        send(eventId, json.writeValueAsBytes(new WaitlistAllocationMessage(eventId, SESSION_ID + 1)));
        container.start();

        assertDeadLetter("session-mismatch", "rejected", "SESSION_MISMATCH", 0);
        assertEquals("PENDING", status(eventId));
        verifyNoMoreInteractions(allocation);
    }

    @Test
    void shouldArchiveTwoDeadDeliveriesOfTheSameMessageOnlyOnce() throws Exception {
        var receivedByArchiver = new CountDownLatch(2);
        archiveContainer.setAfterReceivePostProcessors(message -> {
            receivedByArchiver.countDown();
            return message;
        });
        byte[] invalidJson = "{".getBytes(StandardCharsets.UTF_8);
        send(eventId, invalidJson);
        send(eventId, invalidJson);
        container.start();
        archiveContainer.start();

        assertTrue(receivedByArchiver.await(8, TimeUnit.SECONDS), "两次死信投递均应到达归档监听器");
        archiveContainer.stop();
        assertNull(rabbit.receive(TEST_DLQ), "归档提交后应确认两次死信投递");
        assertEquals(1, archivedCount());
        assertArchivedCause("rejected", "INVALID_JSON");
        verifyNoMoreInteractions(allocation);
    }

    @Test
    void invalidStoredPayloadIsDeadLetteredWithoutRetry() {
        jdbc.update("UPDATE outbox_event SET payload=JSON_OBJECT('sessionId', '100') WHERE id=?", eventId);
        send(eventId);
        container.start();

        assertDeadLetter("invalid-stored-payload", "rejected", "INVALID_EVENT_PAYLOAD", 0);
        assertEquals("PENDING", status(eventId));
        verifyNoMoreInteractions(allocation);
    }

    @Test
    void deadBusinessEventIsDeadLetteredWithoutRetry() {
        jdbc.update("UPDATE outbox_event SET status='DEAD' WHERE id=?", eventId);
        send(eventId);
        container.start();

        assertDeadLetter("dead-business-event", "rejected", "INVALID_EVENT_STATUS", 0);
        assertEquals("DEAD", status(eventId));
        verifyNoMoreInteractions(allocation);
    }

    @Test
    void shouldArchiveLegacyDeadLetterWithoutGuessingApplicationCause() {
        send(eventId, "{".getBytes(StandardCharsets.UTF_8));
        container.start();
        Message failed = rabbit.receive(TEST_DLQ, 8000);
        assertNotNull(failed);

        // 模拟上线前已进入死信队列、没有应用侧诊断记录的消息
        jdbc.update("DELETE FROM waitlist_allocation_failure WHERE event_id=? AND source_queue=?", eventId, TEST_QUEUE);
        failures.archive(failed);

        var page = failures.listArchived(new AdminWaitlistFailureQuery(UUID.fromString(eventId), 1, 20));
        assertEquals(1, page.total());
        var record = page.records().getFirst();
        assertEquals("rejected", record.brokerReason());
        assertEquals("UNKNOWN", record.failureCode());
        assertNull(record.exceptionType());

        var unfiltered = failures.listArchived(new AdminWaitlistFailureQuery(null, 1, 20));
        Long totalArchived = jdbc.queryForObject(
                "SELECT COUNT(*) FROM waitlist_allocation_failure WHERE dead_lettered_at IS NOT NULL",
                Long.class
        );
        assertEquals(totalArchived, unfiltered.total());
        assertEquals(Math.min(20L, unfiltered.total()), unfiltered.records().size());
    }

    private Delivery nextDelivery() throws InterruptedException {
        Delivery delivery = deliveries.poll(8, TimeUnit.SECONDS);
        assertNotNull(delivery, "未收到预期投递");
        return delivery;
    }

    /** 核对首次死信记录，并将其与主队列的失败投递计数分开展示 */
    private void assertDeadLetter(
            String scenario,
            String reason,
            String failureCode,
            Integer... expectedFailedCounts
    ) {
        Message failed = rabbit.receive(TEST_DLQ, 8000);
        assertNotNull(failed, "没有收到死信");
        var properties = failed.getMessageProperties();
        assertEquals(eventId, properties.getMessageId());
        var death = properties.getXDeathHeader().getFirst();
        assertEquals(TEST_QUEUE, death.get("queue"));
        assertEquals(reason, death.get("reason"));
        assertEquals(1L, assertInstanceOf(Number.class, death.get("count")).longValue());
        var failedCounts = deliveries.stream().map(Delivery::failedCount).toList();
        assertEquals(List.of(expectedFailedCounts), failedCounts);

        System.out.printf("WAITLIST_DLQ scenario=%s eventId=%s sourceQueue=%s reason=%s deathCount=%s failedCounts=%s%n",
                scenario, properties.getMessageId(), death.get("queue"), death.get("reason"), death.get("count"), failedCounts);

        assertEquals(0, archivedCount(), "主消费者留下的原因还不是一条死信归档");
        failures.archive(failed);
        assertArchivedCause(reason, failureCode);
    }

    private void assertArchivedCause(String reason, String failureCode) {
        var page = failures.listArchived(new AdminWaitlistFailureQuery(UUID.fromString(eventId), 1, 20));
        assertEquals(1, page.total());
        var record = page.records().getFirst();
        assertEquals(eventId, record.eventId());
        assertEquals(TEST_QUEUE, record.sourceQueue());
        assertEquals(reason, record.brokerReason());
        assertEquals(failureCode, record.failureCode());
        assertNotNull(record.exceptionType());
        assertNotNull(record.deadLetteredAt());
    }

    private long archivedCount() {
        return failures.listArchived(new AdminWaitlistFailureQuery(UUID.fromString(eventId), 1, 20)).total();
    }

    private void assertNoRemainingMessages() {
        // 停止监听后，未确认的消息会重新入队，可能先进入 Broker 退避
        assertNull(rabbit.receive(TEST_QUEUE, 1500));
        assertNull(rabbit.receive(TEST_DLQ));
    }

    private void send(String eventId) {
        send(eventId, json.writeValueAsBytes(new WaitlistAllocationMessage(eventId, SESSION_ID)));
    }

    private void send(String eventId, byte[] body) {
        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(eventId);
        rabbit.send("", TEST_QUEUE, new Message(body, properties));
    }

    private String status(String eventId) {
        return jdbc.queryForObject("SELECT status FROM outbox_event WHERE id=?", String.class, eventId);
    }

    @AfterEach
    void cleanIsolatedFixtures() {
        if (!topologyStarted) {
            return;
        }
        try {
            container.stop();
            archiveContainer.stop();
        } finally {
            try {
                admin.deleteQueue(TEST_QUEUE);
                admin.deleteQueue(TEST_DLQ);
                admin.deleteExchange(TEST_DLX);
            } finally {
                if (eventId != null) {
                    jdbc.update("DELETE FROM waitlist_allocation_failure WHERE event_id=? AND source_queue=?", eventId, TEST_QUEUE);
                    jdbc.update("DELETE FROM outbox_event WHERE id=?", eventId);
                }
            }
        }
    }

    private record Delivery(int failedCount, long nanoTime) {
    }
}
