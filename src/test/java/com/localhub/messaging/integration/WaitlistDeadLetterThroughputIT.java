package com.localhub.messaging.integration;

import com.localhub.messaging.consumer.WaitlistAllocationDeadLetterListener;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.DirectMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 使用隔离队列比较实际死信归档吞吐量，不要求耗时达到固定阈值 */
@Tag("integration")
@ActiveProfiles("local")
@SpringBootTest(properties = {
        "localhub.messaging.rabbitmq.enabled=false",
        "spring.rabbitmq.dynamic=false",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false"
})
class WaitlistDeadLetterThroughputIT {

    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private RabbitTemplate rabbit;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private WaitlistAllocationFailureService failures;

    @Test
    @Timeout(180)
    void comparesOneConsumerWithTwoWaysToUseFourConsumers() throws InterruptedException {
        var modes = List.of(new Mode(1, 1), new Mode(1, 4), new Mode(4, 1));
        for (Mode mode : modes) {
            measure(mode, 48);
        }

        // 每种配置测三次，轮换顺序，避免固定把某种配置放在最后
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < modes.size(); i++) {
                Mode mode = modes.get((round + i) % modes.size());
                long nanos = measure(mode, 480);
                System.out.printf(Locale.ROOT,
                        "DLQ_THROUGHPUT round=%d queues=%d consumersPerQueue=%d messages=480 ms=%.2f perSec=%.2f%n",
                        round + 1, mode.queues(), mode.consumersPerQueue(), nanos / 1_000_000.0,
                        480_000_000_000.0 / nanos);
            }
        }
    }

    private long measure(Mode mode, int messages) throws InterruptedException {
        var admin = new RabbitAdmin(connectionFactory);
        String prefix = "localhub.test.dlq-throughput." + UUID.randomUUID();
        List<String> sources = IntStream.range(0, mode.queues())
                .mapToObj(partition -> prefix + "." + partition)
                .toList();
        int perQueue = messages / mode.queues();

        try {
            for (String source : sources) {
                admin.declareQueue(QueueBuilder.durable(source + ".dlq").quorum().build());
                admin.declareQueue(QueueBuilder.durable(source).quorum()
                        .deadLetterExchange("").deadLetterRoutingKey(source + ".dlq").build());
                seedDeadLetters(source, perQueue);
                awaitReady(admin, source + ".dlq", perQueue);
            }

            long nanos = drain(mode, sources, messages);
            for (String source : sources) {
                assertEquals(0, ready(admin, source + ".dlq"));
                assertEquals(perQueue, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM waitlist_allocation_failure
                        WHERE source_queue = ? AND dead_lettered_at IS NOT NULL
                          AND failure_code = 'INVALID_JSON' AND broker_reason = 'rejected'
                        """, Integer.class, source));
            }
            return nanos;
        } finally {
            for (String source : sources) {
                admin.deleteQueue(source);
                admin.deleteQueue(source + ".dlq");
                jdbc.update("DELETE FROM waitlist_allocation_failure WHERE source_queue = ?", source);
            }
        }
    }

    /** 计时前写好主监听诊断，再由 RabbitMQ 生成真正带有 x-death 的死信 */
    private void seedDeadLetters(String source, int count) {
        var messages = IntStream.range(0, count).mapToObj(i -> {
            UUID eventId = UUID.randomUUID();
            var properties = new MessageProperties();
            properties.setConsumerQueue(source);
            properties.setMessageId(eventId.toString());
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            var message = new Message(new byte[]{'{'}, properties);
            failures.recordCause(message, eventId, WaitlistAllocationFailureCode.INVALID_JSON,
                    new IllegalArgumentException());
            return message;
        }).toList();

        rabbit.invoke(operations -> {
            messages.forEach(message -> operations.send("", source, message));
            operations.waitForConfirmsOrDie(10_000);
            return null;
        });
        rabbit.execute(channel -> {
            for (int i = 0; i < count; i++) {
                var delivery = channel.basicGet(source, false);
                assertNotNull(delivery, "源队列少于预计消息数");
                channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
            }
            return null;
        });
    }

    private long drain(Mode mode, List<String> sources, int messages) throws InterruptedException {
        var archiver = new WaitlistAllocationDeadLetterListener(failures);
        var container = new DirectMessageListenerContainer(connectionFactory);
        container.setQueueNames(sources.stream().map(source -> source + ".dlq").toArray(String[]::new));
        container.setConsumersPerQueue(mode.consumersPerQueue());
        container.setPrefetchCount(1);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);

        var waiting = new CountDownLatch(mode.queues() * mode.consumersPerQueue());
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(messages);
        var calls = new AtomicInteger();
        var finish = new AtomicLong();
        container.setupMessageListener((ChannelAwareMessageListener) (message, channel) -> {
            waiting.countDown();
            assertTrue(start.await(15, TimeUnit.SECONDS));
            calls.incrementAndGet();
            archiver.onMessage(message, channel);
            finish.accumulateAndGet(System.nanoTime(), Math::max);
            done.countDown();
        });
        container.afterPropertiesSet();
        try {
            container.start();
            assertTrue(waiting.await(10, TimeUnit.SECONDS), "并发消费者未全部收到首条投递");
            long begin = System.nanoTime();
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "未在测试时限内排空死信");
            container.stop();
            assertEquals(messages, calls.get(), "本轮不应因归档异常重复投递");
            return finish.get() - begin;
        } finally {
            start.countDown();
            container.destroy();
        }
    }

    private void awaitReady(RabbitAdmin admin, String queue, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ready(admin, queue) != expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(expected, ready(admin, queue), "计时前应已转发全部死信");
    }

    private long ready(RabbitAdmin admin, String queue) {
        var info = admin.getQueueInfo(queue);
        assertNotNull(info);
        return info.getMessageCount();
    }

    private record Mode(int queues, int consumersPerQueue) {
    }
}
