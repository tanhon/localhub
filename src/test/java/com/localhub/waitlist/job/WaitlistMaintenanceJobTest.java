package com.localhub.waitlist.job;

import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 直接调用单轮清理验证场次预算、跨轮游标和异常隔离，不启动真实调度线程
 */
@ExtendWith(MockitoExtension.class)
class WaitlistMaintenanceJobTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-23T08:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final List<Long> FULL_BATCH = LongStream.rangeClosed(1, 100).boxed().toList();

    @Mock private WaitlistEntryMapper mapper;
    @Mock private WaitlistMaintenanceService service;
    private WaitlistMaintenanceJob job;

    @BeforeEach
    void setUp() {
        job = new WaitlistMaintenanceJob(mapper, service, CLOCK);
    }

    @Test
    @DisplayName("没有待处理场次时只查询一次，不调用清理服务")
    void run_shouldSkipWhenNoPendingSession() {
        job.run();

        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("满100个初始场次时全部使用首批预算")
    void run_shouldProcessAtMostOneBatchPerInvocation() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(FULL_BATCH);

        job.run();

        for (Long sessionId : FULL_BATCH) {
            verify(service).settleSession(sessionId, 500);
        }
        verifyNoMoreInteractions(service);
        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("单场次写满500条时排到小场次之后，同轮有额度则继续")
    void run_shouldRequeueFullBatchBehindOtherSessions() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(List.of(1L, 2L));
        when(service.settleSession(1L, 500)).thenReturn(500);
        when(service.settleSession(1L, 750)).thenReturn(42);
        when(service.settleSession(2L, 500)).thenReturn(3);

        job.run();

        var processing = inOrder(service);
        processing.verify(service).settleSession(1L, 500);
        processing.verify(service).settleSession(2L, 500);
        processing.verify(service).settleSession(1L, 750);
        processing.verifyNoMoreInteractions();
        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper, service);
    }

    @Test
    @DisplayName("写满50000条的批次额度即停止，更多记录留待下轮")
    void run_shouldRespectRoundRecordBudgetWithContinuations() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(List.of(1L, 2L));
        when(service.settleSession(eq(1L), anyInt())).thenAnswer(invocation -> invocation.getArgument(1));

        job.run();

        var processing = inOrder(service);
        processing.verify(service).settleSession(1L, 500);
        processing.verify(service).settleSession(2L, 500);
        processing.verify(service, times(65)).settleSession(1L, 750);
        processing.verify(service).settleSession(1L, 250);
        processing.verifyNoMoreInteractions();
        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper, service);
    }

    @Test
    @DisplayName("一个场次失败不阻断后续场次，短批次下轮从头扫描并重试失败场次")
    void run_shouldContinueOtherSessionsAndRetryFailureOnNextScan() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(List.of(1L, 2L));
        when(service.settleSession(1L, 500))
                .thenThrow(new IllegalStateException("测试注入的临时清理异常")).thenReturn(1);
        when(service.settleSession(2L, 500)).thenReturn(1, 0);

        assertDoesNotThrow(job::run);
        assertDoesNotThrow(job::run);

        var processing = inOrder(service);
        processing.verify(service).settleSession(1L, 500);
        processing.verify(service).settleSession(2L, 500);
        processing.verify(service).settleSession(1L, 500);
        processing.verify(service).settleSession(2L, 500);
        processing.verifyNoMoreInteractions();
        verify(mapper, times(2)).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        // Job只能扫描，不能直接把技术异常写成FAILED
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("第101个场次留到下一轮，短批次结束后再从0扫描")
    void run_shouldContinueLaterSessionsAcrossRounds() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100))
                .thenReturn(FULL_BATCH).thenReturn(List.of());
        when(mapper.selectSessionIdsNeedingSettlement(100L, NOW, 100)).thenReturn(List.of(101L));

        job.run();

        verify(service, never()).settleSession(101L, 500);
        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper);

        job.run();
        verify(service).settleSession(101L, 500);

        job.run();

        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(100L, NOW, 100);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verifyNoMoreInteractions();
        for (Long sessionId : FULL_BATCH) {
            verify(service).settleSession(sessionId, 500);
        }
        verifyNoMoreInteractions(service);
    }

    @Test
    @DisplayName("满批后查询到空尾部时重置游标，后续低ID场次能再次得到处理")
    void run_shouldResetCursorAfterEmptyTail() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100))
                .thenReturn(FULL_BATCH).thenReturn(List.of(1L));

        job.run();
        job.run();
        verify(service).settleSession(1L, 500);

        job.run();

        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(100L, NOW, 100);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verifyNoMoreInteractions();
        verify(service, times(2)).settleSession(1L, 500);
    }

    @Test
    @DisplayName("不足一批时下一轮从0查询，而不是跳过低ID的新待处理场次")
    void run_shouldRestartFromZeroAfterShortBatch() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100))
                .thenReturn(List.of(10L, 20L)).thenReturn(List.of(5L));

        job.run();
        job.run();

        verify(mapper, times(2)).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        var processing = inOrder(service);
        processing.verify(service).settleSession(10L, 500);
        processing.verify(service).settleSession(20L, 500);
        processing.verify(service).settleSession(5L, 500);
        processing.verifyNoMoreInteractions();
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("满批中某个场次失败不影响其他99个，也不妨碍下轮推进游标")
    void run_shouldAdvanceCursorEvenWhenSessionFails() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(FULL_BATCH);
        when(mapper.selectSessionIdsNeedingSettlement(100L, NOW, 100)).thenReturn(List.of(101L));
        when(service.settleSession(1L, 500)).thenThrow(new IllegalStateException("测试注入的场次异常"));

        assertDoesNotThrow(job::run);
        job.run();

        for (Long sessionId : FULL_BATCH) {
            verify(service).settleSession(sessionId, 500);
        }
        verify(service).settleSession(101L, 500);
        verifyNoMoreInteractions(service);
        verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verify(mapper).selectSessionIdsNeedingSettlement(100L, NOW, 100);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("首次扫描异常不调用清理服务，下一轮可以正常恢复")
    void run_shouldRecoverFromScanFailureOnNextInvocation() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100))
                .thenThrow(new IllegalStateException("测试注入的查询异常"))
                .thenReturn(List.of(1L));

        assertDoesNotThrow(job::run);
        verifyNoInteractions(service);

        assertDoesNotThrow(job::run);

        verify(mapper, times(2)).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verify(service).settleSession(1L, 500);
        verifyNoMoreInteractions(mapper, service);
    }

    @Test
    @DisplayName("游标已推进后查询异常，下一轮保留原位置重试而不是重置")
    void run_shouldKeepAdvancedCursorWhenScanFails() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(FULL_BATCH);
        when(mapper.selectSessionIdsNeedingSettlement(100L, NOW, 100))
                .thenThrow(new IllegalStateException("测试注入的后续批次查询异常"))
                .thenReturn(List.of(101L));

        job.run();
        assertDoesNotThrow(job::run);
        verify(service, never()).settleSession(101L, 500);

        job.run();

        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verify(mapper, times(2)).selectSessionIdsNeedingSettlement(100L, NOW, 100);
        scans.verifyNoMoreInteractions();
        verify(service).settleSession(101L, 500);
        for (Long sessionId : FULL_BATCH) {
            verify(service).settleSession(sessionId, 500);
        }
        verifyNoMoreInteractions(service);
    }

    @Test
    @DisplayName("模拟应用重启后创建新任务实例，扫描位置重新从0开始")
    void run_shouldStartFromZeroForNewInstance() {
        when(mapper.selectSessionIdsNeedingSettlement(0L, NOW, 100)).thenReturn(FULL_BATCH);
        job.run();

        new WaitlistMaintenanceJob(mapper, service, CLOCK).run();

        verify(mapper, times(2)).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        verifyNoMoreInteractions(mapper);
        for (Long sessionId : FULL_BATCH) {
            verify(service, times(2)).settleSession(sessionId, 500);
        }
        verifyNoMoreInteractions(service);
    }

    @Test
    @DisplayName("每一轮重新读取扫描时间，不沿用上一轮的旧时间")
    void run_shouldReadCurrentTimeForEachRound() {
        Clock advancingClock = mock(Clock.class);
        when(advancingClock.getZone()).thenReturn(ZoneOffset.UTC);
        when(advancingClock.instant()).thenReturn(CLOCK.instant(), CLOCK.instant().plusSeconds(30));
        WaitlistMaintenanceJob timedJob = new WaitlistMaintenanceJob(mapper, service, advancingClock);

        timedJob.run();
        timedJob.run();

        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW, 100);
        scans.verify(mapper).selectSessionIdsNeedingSettlement(0L, NOW.plusSeconds(30), 100);
        scans.verifyNoMoreInteractions();
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("Job不声明整轮事务，事务边界保留在逐场次调用的Service中")
    void job_shouldNotDeclareBatchTransaction() throws NoSuchMethodException {
        assertNull(AnnotatedElementUtils.findMergedAnnotation(
                WaitlistMaintenanceJob.class, Transactional.class));
        assertNull(AnnotatedElementUtils.findMergedAnnotation(
                WaitlistMaintenanceJob.class.getMethod("run"), Transactional.class));
    }
}
