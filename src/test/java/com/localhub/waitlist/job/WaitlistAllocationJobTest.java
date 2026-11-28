package com.localhub.waitlist.job;

import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistAllocationService;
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
 * 直接调用单轮任务验证次数预算、扫描进度和异常隔离，不启动调度线程
 */
@ExtendWith(MockitoExtension.class)
class WaitlistAllocationJobTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-20T08:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final List<Long> FULL_BATCH = LongStream.rangeClosed(1, 20).boxed().toList();

    @Mock private WaitlistEntryMapper mapper;
    @Mock private WaitlistAllocationService service;
    private WaitlistAllocationJob job;

    @BeforeEach
    void setUp() {
        job = new WaitlistAllocationJob(mapper, service, CLOCK);
    }

    @Test
    @DisplayName("没有候选场次时只查询一次，不调用分配服务")
    void run_shouldSkipEmptyBatch() {
        job.run();

        verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("20个场次全部可转正时，每场次最多5次且本轮最多100次")
    void run_shouldBoundEachSessionAndEntireRound() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(FULL_BATCH);
        when(service.allocateOne(anyLong())).thenReturn(true);

        job.run();

        for (Long id : FULL_BATCH) {
            verify(service, times(5)).allocateOne(id);
        }
        verifyNoMoreInteractions(service);
        verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("返回false只结束当前场次，不继续尝试也不阻断下一场次")
    void run_shouldMoveToNextSessionAfterFalse() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(List.of(1L, 2L));
        when(service.allocateOne(2L)).thenReturn(true);

        job.run();

        verify(service).allocateOne(1L);
        verify(service, times(5)).allocateOne(2L);
        verifyNoMoreInteractions(service);
    }

    @Test
    @DisplayName("同场次已成功一次后发生异常，只停止该场次剩余尝试")
    void run_shouldIsolateFailureAfterPartialSuccess() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(List.of(1L, 2L));
        when(service.allocateOne(1L)).thenReturn(true)
                .thenThrow(new IllegalStateException("测试注入的临时异常"));

        assertDoesNotThrow(job::run);

        verify(service, times(2)).allocateOne(1L);
        verify(service).allocateOne(2L);
        verifyNoMoreInteractions(service);
        verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        // Job只扫描候选，不直接把技术异常写成FAILED
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("超过20个候选场次时留到下一轮，短批次处理后回到起点")
    void run_shouldContinueLaterSessionsAcrossRounds() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20))
                .thenReturn(FULL_BATCH).thenReturn(List.of());
        when(mapper.selectSessionIdsForAllocation(20L, NOW, 20)).thenReturn(List.of(21L));

        job.run();
        verify(service, never()).allocateOne(21L);
        verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        verifyNoMoreInteractions(mapper);

        job.run();
        verify(service).allocateOne(21L);

        job.run();
        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        scans.verify(mapper).selectSessionIdsForAllocation(20L, NOW, 20);
        scans.verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        scans.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName("满批后没有更多结果时，下一轮重新从0扫描")
    void run_shouldResetCursorAfterEmptyTail() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20))
                .thenReturn(FULL_BATCH).thenReturn(List.of());

        job.run();
        job.run();
        job.run();

        var scans = inOrder(mapper);
        scans.verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        scans.verify(mapper).selectSessionIdsForAllocation(20L, NOW, 20);
        scans.verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        scans.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName("未满一批的场次下一轮可以再次获得处理机会")
    void run_shouldRevisitShortBatchOnNextRound() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(List.of(1L));

        job.run();
        job.run();

        verify(mapper, times(2)).selectSessionIdsForAllocation(0L, NOW, 20);
        verify(service, times(2)).allocateOne(1L);
        verifyNoMoreInteractions(mapper, service);
    }

    @Test
    @DisplayName("已经推进游标后查询失败，后续保留原位置重试")
    void run_shouldKeepCursorWhenScanFails() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(FULL_BATCH);
        when(mapper.selectSessionIdsForAllocation(20L, NOW, 20))
                .thenThrow(new IllegalStateException("测试注入的查询异常"))
                .thenReturn(List.of(21L));

        job.run();
        assertDoesNotThrow(job::run);
        job.run();

        verify(mapper).selectSessionIdsForAllocation(0L, NOW, 20);
        verify(mapper, times(2)).selectSessionIdsForAllocation(20L, NOW, 20);
        verify(service).allocateOne(21L);
    }

    @Test
    @DisplayName("场次失败不会阻止本批剩余场次，也不会阻止游标推进")
    void run_shouldAdvanceCursorEvenWhenSessionFails() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(FULL_BATCH);
        when(service.allocateOne(1L)).thenThrow(new IllegalStateException("测试注入的场次异常"));

        assertDoesNotThrow(job::run);
        job.run();

        for (Long id : FULL_BATCH) {
            verify(service).allocateOne(id);
        }
        verify(mapper).selectSessionIdsForAllocation(20L, NOW, 20);
        verifyNoMoreInteractions(service);
    }

    @Test
    @DisplayName("模拟重启创建新任务实例后，从0重新扫描")
    void run_shouldStartFromZeroForNewInstance() {
        when(mapper.selectSessionIdsForAllocation(0L, NOW, 20)).thenReturn(FULL_BATCH);
        job.run();

        new WaitlistAllocationJob(mapper, service, CLOCK).run();

        verify(mapper, times(2)).selectSessionIdsForAllocation(0L, NOW, 20);
        verify(mapper, never()).selectSessionIdsForAllocation(20L, NOW, 20);
    }

    @Test
    @DisplayName("Job不能声明覆盖整轮工作的事务")
    void job_shouldNotDeclareBatchTransaction() throws NoSuchMethodException {
        assertNull(AnnotatedElementUtils.findMergedAnnotation(
                WaitlistAllocationJob.class, Transactional.class));
        assertNull(AnnotatedElementUtils.findMergedAnnotation(
                WaitlistAllocationJob.class.getMethod("run"), Transactional.class));
    }
}
