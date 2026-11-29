package com.localhub.outbox.job;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.messaging.publisher.WaitlistAllocationPublisher;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxPublicationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.AmqpException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 区分发送失败、确认回写失败和线程中断 */
class OutboxPublicationJobTest {

    private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final OutboxPublicationClaim FIRST =
            new OutboxPublicationClaim("event-1", TYPE, "attempt-1", "{\"sessionId\":100}");
    private static final OutboxPublicationClaim SECOND =
            new OutboxPublicationClaim("event-2", TYPE, "attempt-2", "{\"sessionId\":100}");
    private static final OutboxPublicationClaim THIRD =
            new OutboxPublicationClaim("event-3", TYPE, "attempt-3", "{\"sessionId\":101}");

    private final OutboxEventMapper events = mock(OutboxEventMapper.class);
    private final OutboxPublicationService publication = mock(OutboxPublicationService.class);
    private final WaitlistAllocationPublisher publisher = mock(WaitlistAllocationPublisher.class);
    private final ThreadPoolTaskExecutor workers = new ThreadPoolTaskExecutor();
    private final OutboxPublicationJob job =
            new OutboxPublicationJob(events, publication, publisher, JsonMapper.builder().build(), CLOCK, workers, mock(OutboxTaskMonitor.class));

    @BeforeEach
    void prepareCandidates() {
        workers.setMaxPoolSize(1);
        workers.setQueueCapacity(2);
        workers.initialize();
        // 同一场次的两条事件仍应使用两个不同的消息ID
        when(events.selectPublishCandidateIds(TYPE, LocalDateTime.now(CLOCK), 5))
                .thenReturn(List.of(FIRST.eventId(), SECOND.eventId()));
        when(publication.claimForPublish(FIRST.eventId(), TYPE, 30L)).thenReturn(Optional.of(FIRST));
        when(publication.claimForPublish(SECOND.eventId(), TYPE, 30L)).thenReturn(Optional.of(SECOND));
    }

    @AfterEach
    void stopWorkers() {
        workers.destroy();
    }

    @Test
    void sendFailureShouldBeRecordedBeforeContinuingToTheNextEvent() throws InterruptedException {
        var failure = new AmqpException("模拟发送失败");
        doThrow(failure).doNothing().when(publisher).publish(any(WaitlistAllocationMessage.class));

        job.run();

        var order = inOrder(publication, publisher);
        order.verify(publication).claimForPublish(FIRST.eventId(), TYPE, 30L);
        order.verify(publisher).publish(any(WaitlistAllocationMessage.class));
        order.verify(publication).recordPublishFailure(FIRST, failure);
        order.verify(publication).claimForPublish(SECOND.eventId(), TYPE, 30L);
        order.verify(publisher).publish(any(WaitlistAllocationMessage.class));
        order.verify(publication).confirmPublished(SECOND);
        verify(publication, never()).confirmPublished(FIRST);
    }

    @Test
    void confirmationWriteFailureShouldNotBeRecordedAsSendFailure() throws InterruptedException {
        when(publication.confirmPublished(FIRST))
                .thenThrow(new DataAccessResourceFailureException("模拟确认回写失败"));

        job.run();

        verify(publication).confirmPublished(FIRST);
        verify(publisher, times(2)).publish(any(WaitlistAllocationMessage.class));
        verify(publication).confirmPublished(SECOND);
        verify(publication).claimForPublish(FIRST.eventId(), TYPE, 30L);
        verify(publication).claimForPublish(SECOND.eventId(), TYPE, 30L);
        verifyNoMoreInteractions(publication);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "{}", "{\"sessionId\":null}", "{\"sessionId\":0}", "{\"sessionId\":-1}",
            "{\"sessionId\":731.9}", "{\"sessionId\":\"731\"}", "{\"sessionId\":9223372036854775808}",
            "{", "{\"sessionId\":731} {}"})
    void invalidPayloadStopsPublishingWithoutSchedulingRetry(String json) throws InterruptedException {
        var invalid = new OutboxPublicationClaim(FIRST.eventId(), TYPE, FIRST.attemptId(), json);
        when(publication.claimForPublish(FIRST.eventId(), TYPE, 30L)).thenReturn(Optional.of(invalid));

        job.run();

        verify(publication).recordInvalidPayload(invalid);
        verify(publication, never()).recordPublishFailure(any(), any());
        verify(publication, never()).confirmPublished(invalid);
        verify(publisher).publish(new WaitlistAllocationMessage(SECOND.eventId(), 100L));
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void interruptionShouldLeaveTheClaimForExpiryAndStopTheBatch() throws InterruptedException {
        doThrow(new InterruptedException()).when(publisher).publish(any(WaitlistAllocationMessage.class));

        try {
            job.run();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // 清除本测试线程的中断状态，不影响其他测试
            Thread.interrupted();
        }

        verify(publisher).publish(any(WaitlistAllocationMessage.class));
        verify(publication).claimForPublish(FIRST.eventId(), TYPE, 30L);
        verifyNoMoreInteractions(publication, publisher);
    }

    @Test
    void anotherCandidateShouldBeClaimedOnlyAfterOneWorkerFinishes() throws Exception {
        workers.setMaxPoolSize(2);
        workers.setCorePoolSize(2);
        when(events.selectPublishCandidateIds(TYPE, LocalDateTime.now(CLOCK), 5))
                .thenReturn(List.of(FIRST.eventId(), SECOND.eventId(), THIRD.eventId()));
        when(publication.claimForPublish(THIRD.eventId(), TYPE, 30L)).thenReturn(Optional.of(THIRD));

        var publishing = new CountDownLatch(2);
        var finishFirst = new CountDownLatch(1);
        var finishSecond = new CountDownLatch(1);
        var thirdStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            WaitlistAllocationMessage message = invocation.getArgument(0);
            if (message.eventId().equals(THIRD.eventId())) {
                thirdStarted.countDown();
                return null;
            }
            publishing.countDown();
            var release = message.eventId().equals(FIRST.eventId()) ? finishFirst : finishSecond;
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(publisher).publish(any(WaitlistAllocationMessage.class));

        try (var scanner = Executors.newSingleThreadExecutor()) {
            var batch = scanner.submit(job::run);
            try {
                assertTrue(publishing.await(5, TimeUnit.SECONDS));
                verify(publication, never()).claimForPublish(THIRD.eventId(), TYPE, 30L);
                finishSecond.countDown();
                assertTrue(thirdStarted.await(5, TimeUnit.SECONDS));
                verify(publication).confirmPublished(SECOND);
                verify(publication, never()).confirmPublished(FIRST);
            } finally {
                finishFirst.countDown();
                finishSecond.countDown();
            }
            batch.get(5, TimeUnit.SECONDS);
        }
        verify(publication).confirmPublished(FIRST);
        verify(publication).confirmPublished(THIRD);
    }
}
