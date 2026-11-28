package com.localhub.messaging.publisher;

import com.localhub.messaging.config.WaitlistAllocationRouting;
import com.localhub.messaging.message.WaitlistAllocationMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证发送结果、消息格式与中断传播，不连接真实中间件 */
class WaitlistAllocationPublisherTest {

    private final RabbitTemplate template = mock(RabbitTemplate.class);
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final WaitlistAllocationMessage signal = new WaitlistAllocationMessage("event-1", 100L);
    private WaitlistAllocationPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new WaitlistAllocationPublisher(template, jsonMapper, new WaitlistAllocationRouting(1));
    }

    @Test
    void shouldRouteBySessionRatherThanEventId() throws InterruptedException {
        publisher = new WaitlistAllocationPublisher(template, jsonMapper, new WaitlistAllocationRouting(3));
        completeWith(true);
        publisher.publish(new WaitlistAllocationMessage("first", 100L));
        publisher.publish(new WaitlistAllocationMessage("duplicate-session", 100L));
        publisher.publish(new WaitlistAllocationMessage("other-session", 101L));

        verify(template, times(2)).send(eq("localhub.events"), eq("waitlist.allocate.1"),
                any(Message.class), any(CorrelationData.class));
        verify(template).send(eq("localhub.events"), eq("waitlist.allocate.2"),
                any(Message.class), any(CorrelationData.class));
    }

    @Test
    void shouldSendPersistentJsonAndWaitForAck() throws InterruptedException {
        completeWith(true);
        publisher.publish(signal);

        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        ArgumentCaptor<CorrelationData> correlation = ArgumentCaptor.forClass(CorrelationData.class);
        verify(template).send(
                eq("localhub.events"),
                eq("waitlist.allocate"),
                message.capture(),
                correlation.capture()
        );
        assertEquals(signal, jsonMapper.readValue(message.getValue().getBody(), WaitlistAllocationMessage.class));
        assertEquals(MessageProperties.CONTENT_TYPE_JSON, message.getValue().getMessageProperties().getContentType());
        assertEquals(MessageDeliveryMode.PERSISTENT, message.getValue().getMessageProperties().getDeliveryMode());
        assertEquals("event-1", message.getValue().getMessageProperties().getMessageId());
        assertNotNull(correlation.getValue().getId());
    }

    @Test
    void shouldRejectReturnEvenWhenBrokerAcknowledgesPublish() {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.setReturned(new ReturnedMessage(
                    invocation.getArgument(2),
                    312,
                    "NO_ROUTE",
                    "localhub.events",
                    "waitlist.allocate"
            ));
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        assertThrows(AmqpException.class, () -> publisher.publish(signal));
    }

    @Test
    void shouldRejectNack() {
        completeWith(false);
        assertThrows(AmqpException.class, () -> publisher.publish(signal));
    }

    @Test
    void shouldPreserveExceptionalConfirmationCause() {
        IllegalStateException cause = new IllegalStateException("simulated connection failure");
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().completeExceptionally(cause);
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        AmqpException error = assertThrows(AmqpException.class, () -> publisher.publish(signal));
        assertSame(cause, error.getCause().getCause());
    }

    @Test
    void shouldPropagateImmediateSendFailure() {
        AmqpException failure = new AmqpException("simulated send failure");
        doThrow(failure).when(template).send(
                anyString(), anyString(), any(Message.class), any(CorrelationData.class)
        );
        assertSame(failure, assertThrows(AmqpException.class, () -> publisher.publish(signal)));
    }

    @Test
    void shouldTreatConfirmationTimeoutAsUnknownWithoutWaitingFiveSeconds() throws Exception {
        @SuppressWarnings("unchecked")
        CompletableFuture<CorrelationData.Confirm> future = mock(CompletableFuture.class);
        when(future.get(5L, TimeUnit.SECONDS)).thenThrow(new TimeoutException("simulated timeout"));

        // 只替换本用例创建的结果容器，立即制造超时，不靠sleep拖慢测试
        try (MockedConstruction<CorrelationData> construction = mockConstruction(
                CorrelationData.class,
                (mock, context) -> when(mock.getFuture()).thenReturn(future)
        )) {
            AmqpException error = assertThrows(AmqpException.class, () -> publisher.publish(signal));
            assertInstanceOf(TimeoutException.class, error.getCause());
            assertEquals(1, construction.constructed().size());
            verify(future).get(5L, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldPropagateInterruptionFromARealWaitingThread() throws InterruptedException {
        CountDownLatch sent = new CountDownLatch(1);
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        doAnswer(invocation -> {
            // 不完成Future，让工作线程进入可中断的等待
            sent.countDown();
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        Thread worker = new Thread(() -> {
            try {
                publisher.publish(signal);
                outcome.set(new AssertionError("不应该把未确认发布当成成功"));
            } catch (Throwable error) {
                outcome.set(error);
            }
        }, "publisher-interruption-test");

        worker.start();
        try {
            assertTrue(sent.await(3, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(3000);
            assertFalse(worker.isAlive());
            assertInstanceOf(InterruptedException.class, outcome.get());
        } finally {
            worker.interrupt();
            worker.join(3000);
        }
    }

    @Test
    void repeatedPublicationShouldKeepEventIdButUseDifferentAttemptIds() throws InterruptedException {
        completeWith(true);
        publisher.publish(signal);
        publisher.publish(signal);

        ArgumentCaptor<Message> messages = ArgumentCaptor.forClass(Message.class);
        ArgumentCaptor<CorrelationData> correlations = ArgumentCaptor.forClass(CorrelationData.class);
        verify(template, times(2)).send(anyString(), anyString(), messages.capture(), correlations.capture());
        assertNotEquals(correlations.getAllValues().get(0).getId(), correlations.getAllValues().get(1).getId());
        for (Message message : messages.getAllValues()) {
            assertEquals("event-1", message.getMessageProperties().getMessageId());
        }
    }

    @ParameterizedTest
    @MethodSource("invalidSignals")
    void shouldRejectInvalidSignalsBeforeSending(WaitlistAllocationMessage invalid) {
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(invalid));
        verifyNoInteractions(template);
    }

    static Stream<WaitlistAllocationMessage> invalidSignals() {
        return Stream.of(
                null,
                new WaitlistAllocationMessage(null, 100L),
                new WaitlistAllocationMessage("", 100L),
                new WaitlistAllocationMessage(" ", 100L),
                new WaitlistAllocationMessage("event-1", null),
                new WaitlistAllocationMessage("event-1", 0L),
                new WaitlistAllocationMessage("event-1", -1L)
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"false", "true"})
    void shouldRespectPublisherSwitch(String enabled) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(WaitlistAllocationPublisher.class)
                .withBean(RabbitTemplate.class, () -> template)
                .withBean(WaitlistAllocationRouting.class, () -> new WaitlistAllocationRouting(1))
                .withBean(JsonMapper.class, () -> jsonMapper);
        if (enabled != null) {
            runner = runner.withPropertyValues("localhub.messaging.rabbitmq.enabled=" + enabled);
        }
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals("true".equals(enabled) ? 1 : 0,
                    context.getBeansOfType(WaitlistAllocationPublisher.class).size());
        });
    }

    private void completeWith(boolean ack) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }
}
