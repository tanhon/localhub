package com.localhub.outbox.job;

import com.localhub.outbox.domain.OutboxProcessingClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxEventFailureService;
import com.localhub.outbox.service.OutboxEventProcessingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.*;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 直接触发一轮，不启动定时线程，验证批次边界与错误隔离 */
class OutboxEventProcessingJobTest {
    private static final Instant NOW = Instant.parse("2026-10-31T02:00:00.123Z");
    private static final List<String> FULL_BATCH = IntStream.range(0, 20)
            .mapToObj(i -> "event-%02d".formatted(i)).toList();
    private final OutboxEventMapper mapper = mock(OutboxEventMapper.class);
    private final OutboxEventProcessingService processor = mock(OutboxEventProcessingService.class);
    private final OutboxEventFailureService failures = mock(OutboxEventFailureService.class);
    private final OutboxEventProcessingJob job = new OutboxEventProcessingJob(
            mapper, processor, failures, Clock.fixed(NOW, ZoneId.of("Asia/Shanghai")), mock(OutboxTaskMonitor.class));

    @BeforeEach
    void stubClaims() {
        when(processor.claim(anyString())).thenAnswer(invocation -> claim(invocation.getArgument(0)));
    }

    @Test
    void emptyBatch_shouldNotInvokeServices() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(List.of());
        job.run();
        verify(mapper).selectPendingIds(null, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), 20);
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(processor, failures);
    }

    @Test
    void fullBatch_shouldProcess20OnlyAndNotFetchAnotherBatch() {
        var ids = FULL_BATCH;
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(ids);
        when(processor.processOne(any(OutboxProcessingClaim.class))).thenReturn(true);
        job.run();
        for (String id : ids) {
            verify(processor).claim(id);
            verify(processor).processOne(claim(id));
        }
        verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        verifyNoMoreInteractions(mapper, processor);
        verifyNoInteractions(failures);
    }

    @Test
    void processingFailure_shouldRecordOnceThenContinueWithLaterEvent() {
        var error = new IllegalStateException("TEST_PROCESSING_FAILURE");
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(List.of("bad", "good", "skip"));
        when(processor.processOne(claim("bad"))).thenThrow(error);
        when(processor.processOne(claim("good"))).thenReturn(true);
        when(failures.recordFailure(claim("bad"), error)).thenReturn(true);
        job.run();
        var order = inOrder(processor, failures);
        order.verify(processor).claim("bad");
        order.verify(processor).processOne(claim("bad"));
        order.verify(failures).recordFailure(claim("bad"), error);
        order.verify(processor).claim("good");
        order.verify(processor).processOne(claim("good"));
        order.verify(processor).claim("skip");
        order.verify(processor).processOne(claim("skip"));
        verifyNoMoreInteractions(processor, failures);
    }

    @Test
    void failureRecordingFailure_shouldNotBlockNextEventOrRetryInSameRound() {
        var error = new IllegalStateException("TEST_PROCESSING_FAILURE");
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(List.of("bad", "good"));
        when(processor.processOne(claim("bad"))).thenThrow(error);
        when(failures.recordFailure(claim("bad"), error)).thenThrow(new DataAccessResourceFailureException("TEST_DB_FAILURE"));
        assertDoesNotThrow(job::run);
        verify(failures).recordFailure(claim("bad"), error);
        verify(processor).claim("bad");
        verify(processor).processOne(claim("bad"));
        verify(processor).claim("good");
        verify(processor).processOne(claim("good"));
        verifyNoMoreInteractions(processor, failures);
    }

    @Test
    void claimConflictOrFailure_shouldSkipCandidateAndContinue() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(List.of("busy", "unavailable", "good"));
        when(processor.claim("busy")).thenReturn(null);
        when(processor.claim("unavailable")).thenThrow(new DataAccessResourceFailureException("TEST_DB_FAILURE"));
        when(processor.processOne(claim("good"))).thenReturn(true);

        assertDoesNotThrow(job::run);

        verify(processor, never()).processOne(claim("busy"));
        verify(processor, never()).processOne(claim("unavailable"));
        verify(processor).processOne(claim("good"));
        verifyNoInteractions(failures);
    }

    @Test
    void unavailableProcessing_shouldKeepLeaseForRecoveryWithoutCountingFailure() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(List.of("unavailable", "good"));
        when(processor.processOne(claim("unavailable")))
                .thenThrow(new DataAccessResourceFailureException("TEST_DB_FAILURE"));

        assertDoesNotThrow(job::run);

        verify(processor).processOne(claim("good"));
        verifyNoInteractions(failures);
    }

    @Test
    void scanFailure_shouldEndRoundAndAllowNextInvocation() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20)))
                .thenThrow(new DataAccessResourceFailureException("TEST_DB_FAILURE"))
                .thenReturn(List.of("later"));
        assertDoesNotThrow(job::run);
        verifyNoInteractions(processor, failures);
        job.run();
        verify(processor).processOne(claim("later"));
        verify(mapper, times(2)).selectPendingIds(isNull(), any(), eq(20));
    }

    @Test
    void fullBatchOfProcessingAndRecordingFailures_shouldAdvanceThenWrapAfterShortBatch() {
        var error = new IllegalStateException("TEST_PROCESSING_FAILURE");
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(FULL_BATCH);
        when(mapper.selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20)))
                .thenReturn(List.of("event-20"));
        when(processor.processOne(any(OutboxProcessingClaim.class))).thenAnswer(invocation -> {
            if (FULL_BATCH.contains(invocation.<OutboxProcessingClaim>getArgument(0).eventId())) throw error;
            return true;
        });
        when(failures.recordFailure(any(OutboxProcessingClaim.class), same(error)))
                .thenThrow(new DataAccessResourceFailureException("TEST_RECORDING_FAILURE"));

        job.run();
        verify(processor, never()).processOne(claim("event-20"));
        job.run();
        verify(processor).processOne(claim("event-20"));
        job.run();

        var order = inOrder(mapper);
        order.verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        order.verify(mapper).selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20));
        order.verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        order.verifyNoMoreInteractions();
        for (String id : FULL_BATCH) {
            verify(processor, times(2)).processOne(claim(id));
            verify(failures, times(2)).recordFailure(claim(id), error);
        }
    }

    @Test
    void fullBatchOfSkippedEvents_shouldAdvanceThenResetOnEmptyTail() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(FULL_BATCH);
        when(mapper.selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20))).thenReturn(List.of());

        // processOne默认返回false，扫描位置仍应推进
        job.run();
        job.run();
        job.run();

        var order = inOrder(mapper);
        order.verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        order.verify(mapper).selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20));
        order.verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        order.verifyNoMoreInteractions();
        for (String id : FULL_BATCH) verify(processor, times(2)).processOne(claim(id));
        verifyNoInteractions(failures);
    }

    @Test
    void scanFailureAfterFullBatch_shouldKeepNonNullCursorUntilNextRound() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(FULL_BATCH);
        when(mapper.selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20)))
                .thenThrow(new DataAccessResourceFailureException("TEST_SCAN_FAILURE"))
                .thenReturn(List.of("event-20"));

        job.run();
        assertDoesNotThrow(job::run);
        verify(processor, never()).processOne(claim("event-20"));
        job.run();

        verify(mapper).selectPendingIds(isNull(), any(), eq(20));
        verify(mapper, times(2)).selectPendingIds(eq(FULL_BATCH.getLast()), any(), eq(20));
        verify(processor).processOne(claim("event-20"));
        verifyNoInteractions(failures);
    }

    @Test
    void recreatedJob_shouldScanFromHeadRatherThanReuseOldInstanceCursor() {
        when(mapper.selectPendingIds(isNull(), any(), eq(20))).thenReturn(FULL_BATCH);
        job.run();

        var restartedJob = new OutboxEventProcessingJob(mapper, processor, failures,
                Clock.fixed(NOW, ZoneOffset.UTC), mock(OutboxTaskMonitor.class));
        restartedJob.run();

        verify(mapper, times(2)).selectPendingIds(isNull(), any(), eq(20));
        verifyNoMoreInteractions(mapper);
    }

    private static OutboxProcessingClaim claim(String id) {
        return new OutboxProcessingClaim(id, "85dc6a8e-0d1c-407c-ac75-979edb5a5965");
    }
}
