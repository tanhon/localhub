package com.localhub.messaging.integration;

import com.localhub.outbox.job.OutboxTaskMonitor;
import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.messaging.publisher.WaitlistAllocationPublisher;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.job.OutboxPublicationJob;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxPublicationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用隔离的临时拓扑验证真实发送，不向正式候补队列投递测试信号 */
@Tag("integration")
@Timeout(20)
@ActiveProfiles("local")
@DirtiesContext
@SpringBootTest(
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false",
                "localhub.outbox.publication.enabled=false"
        }
)
class WaitlistAllocationPublisherIT {

    @Autowired
    private WaitlistAllocationPublisher publisher;
    @Autowired
    private AmqpAdmin admin;
    @Autowired
    private JsonMapper jsonMapper;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private OutboxEventMapper events;
    @Autowired
    private OutboxPublicationService publication;
    @Autowired
    private Clock clock;
    @MockitoSpyBean
    private RabbitTemplate template;

    private String exchangeName;
    private String queueName;

    @BeforeEach
    void createIsolatedTopology() {
        String unique = UUID.randomUUID().toString();
        exchangeName = "localhub.test.publisher.exchange." + unique;
        queueName = "localhub.test.publisher.queue." + unique;
        DirectExchange exchange = new DirectExchange(exchangeName, true, false);
        Queue queue = QueueBuilder.durable(queueName).quorum().build();
        admin.declareExchange(exchange);
        admin.declareQueue(queue);
        admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with("matched"));
    }

    @AfterEach
    void removeOnlyThisTestsTopology() {
        try {
            if (queueName != null) {
                admin.deleteQueue(queueName);
            }
        } finally {
            if (exchangeName != null) {
                admin.deleteExchange(exchangeName);
            }
        }
    }

    @Test
    void shouldConfirmAndDeliverJsonToIsolatedQueue() throws InterruptedException {
        redirectToIsolatedExchange("matched", new AtomicReference<>());
        WaitlistAllocationMessage signal = new WaitlistAllocationMessage("it-" + UUID.randomUUID(), 100L);
        publisher.publish(signal);

        Message delivered = template.receive(queueName, 3000);
        assertNotNull(delivered);
        assertEquals(signal, jsonMapper.readValue(delivered.getBody(), WaitlistAllocationMessage.class));
        assertEquals(signal.eventId(), delivered.getMessageProperties().getMessageId());
        // 接收后的属性保存到receivedDeliveryMode，不能拿出站deliveryMode字段判断
        assertEquals(MessageDeliveryMode.PERSISTENT,
                delivered.getMessageProperties().getReceivedDeliveryMode());
    }

    @Test
    void jobShouldPublishAnOutboxRowToRealRabbitMqAndRecordConfirmation() {
        redirectToIsolatedExchange("matched", new AtomicReference<>());
        var type = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
        var now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC
        );
        var event = new OutboxEvent();
        event.setId(UUID.randomUUID().toString());
        event.setEventType(type);
        event.setDedupKey("PUBLICATION_JOB_IT:" + event.getId());
        event.setPayload("{\"sessionId\":100}");
        // 不让其他实例的旧通知任务处理本测试行
        event.setStatus(OutboxEventStatus.DONE);
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        event.setUpdatedAt(now);
        event.setPublishStatus(OutboxPublishStatus.READY);
        event.setNextPublishAt(now);
        event.setPublishAttemptCount(0L);
        assertEquals(1, events.insert(event));

        var workers = new ThreadPoolTaskExecutor();
        workers.initialize();
        try {
            // 只限制本次候选范围，领取和回写仍由真实 Service 操作 MySQL
            var scan = mock(OutboxEventMapper.class);
            when(scan.selectPublishCandidateIds(eq(type), any(LocalDateTime.class), eq(5)))
                    .thenReturn(List.of(event.getId()));
            var job = new OutboxPublicationJob(scan, publication, publisher, jsonMapper, clock, workers, mock(OutboxTaskMonitor.class));

            job.run();

            Message delivered = template.receive(queueName, 3000);
            assertNotNull(delivered);
            OutboxEvent saved = events.selectById(event.getId());
            assertAll(
                    () -> assertEquals(new WaitlistAllocationMessage(event.getId(), 100L),
                            jsonMapper.readValue(delivered.getBody(), WaitlistAllocationMessage.class)),
                    () -> assertEquals(event.getId(), delivered.getMessageProperties().getMessageId()),
                    () -> assertEquals(OutboxPublishStatus.CONFIRMED, saved.getPublishStatus()),
                    () -> assertEquals(1L, saved.getPublishAttemptCount()),
                    () -> assertNull(saved.getPublishAttemptId()),
                    () -> assertEquals(event.getStatus(), saved.getStatus())
            );
        } finally {
            workers.destroy();
            events.deleteById(event.getId());
        }
    }

    @Test
    void shouldObserveRealReturnAndAckButRejectPublishAsSuccess() throws Exception {
        AtomicReference<CorrelationData> attempt = new AtomicReference<>();
        redirectToIsolatedExchange("no-matching-binding", attempt);

        assertThrows(AmqpException.class, () -> publisher.publish(
                new WaitlistAllocationMessage("it-" + UUID.randomUUID(), 100L)
        ));

        CorrelationData correlation = attempt.get();
        assertNotNull(correlation);
        assertTrue(correlation.getFuture().get(3, TimeUnit.SECONDS).ack());
        assertNotNull(correlation.getReturned());
        assertEquals(312, correlation.getReturned().getReplyCode());
        assertNull(template.receive(queueName));
    }

    @Test
    void shouldRejectSendingFromExistingDatabaseTransaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        assertThrows(IllegalTransactionStateException.class, () -> transaction.executeWithoutResult(status -> {
            try {
                publisher.publish(new WaitlistAllocationMessage("not-sent", 100L));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }));
        verify(template, never()).send(
                eq(RabbitMqTopologyConfiguration.EVENTS_EXCHANGE),
                eq(RabbitMqTopologyConfiguration.ALLOCATION_ROUTING_KEY),
                any(Message.class),
                any(CorrelationData.class)
        );
    }

    /** 只改本次测试的目的地，消息构造、确认等待与失败判断仍执行真实发送器代码 */
    private void redirectToIsolatedExchange(
            String routingKey,
            AtomicReference<CorrelationData> attempt
    ) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            attempt.set(correlation);
            template.send(
                    exchangeName,
                    routingKey,
                    invocation.getArgument(2),
                    correlation
            );
            return null;
        }).when(template).send(
                eq(RabbitMqTopologyConfiguration.EVENTS_EXCHANGE),
                eq(RabbitMqTopologyConfiguration.ALLOCATION_ROUTING_KEY),
                any(Message.class),
                any(CorrelationData.class)
        );
    }
}
