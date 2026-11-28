package com.localhub.outbox.job;

import com.localhub.outbox.domain.OutboxProcessingClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxEventFailureService;
import com.localhub.outbox.service.OutboxEventProcessingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 定时扫描到期事件，逐条调用独立事务处理
 *
 */
public class OutboxEventProcessingJob {

    private static final Logger log =
            LoggerFactory.getLogger(OutboxEventProcessingJob.class);

    private static final int BATCH_SIZE = 20;

    // 跨轮保存扫描位置，null表示从头开始
    private String afterEventId;

    private final OutboxEventMapper outboxEventMapper;
    private final OutboxEventProcessingService outboxEventProcessingService;
    private final OutboxEventFailureService outboxEventFailureService;
    private final Clock clock;
    private final OutboxTaskMonitor monitor;


    /**
     * 注入扫描、处理、失败记录以及时间来源
     *
     * @param outboxEventMapper
     * @param outboxEventProcessingService
     * @param outboxEventFailureService
     * @param clock
     * @param monitor 记录任务扫描进度和轮次耗时
     */
    public OutboxEventProcessingJob(
            OutboxEventMapper outboxEventMapper,
            OutboxEventProcessingService outboxEventProcessingService,
            OutboxEventFailureService outboxEventFailureService,
            Clock clock,
            OutboxTaskMonitor monitor
    ) {
        this.outboxEventMapper = outboxEventMapper;
        this.outboxEventProcessingService = outboxEventProcessingService;
        this.outboxEventFailureService = outboxEventFailureService;
        this.clock = clock;
        this.monitor = monitor;
    }

    @Scheduled(
            fixedDelayString =
                    "${localhub.outbox.processing.interval-ms:5000}",
            initialDelayString =
                    "${localhub.outbox.processing.interval-ms:5000}"
    )
    public void run() {
        long started = monitor.roundStarted(OutboxTaskMonitor.Task.NOTIFICATION);
        try {
            processBatch();
        } finally {
            monitor.roundFinished(OutboxTaskMonitor.Task.NOTIFICATION, started);
        }
    }

    private void processBatch() {
        List<String> eventIds;

        try {
            LocalDateTime scanTime = LocalDateTime.ofInstant(
                    clock.instant().truncatedTo(ChronoUnit.MILLIS),
                    ZoneOffset.UTC
            );

            eventIds = outboxEventMapper.selectPendingIds(
                    afterEventId,
                    scanTime,
                    BATCH_SIZE
            );
            monitor.scanned(OutboxTaskMonitor.Task.NOTIFICATION);
        } catch (RuntimeException exception) {
            log.error(
                    "Outbox扫描失败，等待下轮重试，异常类型 = {}",
                    exception.getClass().getName()
            );
            return;
        }

        if (eventIds.isEmpty()) {
            // 当前扫描位置之后没有需要处理的事件，下轮从头检查
            afterEventId = null;
            return;
        }

        int completedCount = 0;
        int skippedCount = 0;
        int failedCount = 0;

        for (String eventId : eventIds) {
            OutboxProcessingClaim claim;
            try {
                claim = outboxEventProcessingService.claim(eventId);
            } catch (RuntimeException claimFailure) {
                failedCount++;
                log.warn("Outbox领取失败，eventId={}，异常类型={}", eventId, claimFailure.getClass().getName());
                continue;
            }

            if (claim == null) {
                skippedCount++;
                continue;
            }

            try {
                boolean completed =
                        outboxEventProcessingService.processOne(claim);

                if (completed) {
                    completedCount++;
                } else {
                    skippedCount++;
                }
            } catch (TransientDataAccessException | RecoverableDataAccessException
                     | DataAccessResourceFailureException | TransactionException unavailable) {
                failedCount++;
                // 临时存储故障由领取到期后接管，保留事件的业务失败额度。
                log.warn("Outbox处理暂不可用，eventId={}，异常类型={}", eventId, unavailable.getClass().getName());
            } catch (RuntimeException processingFailureException) {
                failedCount++;

                // 调用通过Spring代理返回，处理事务此时已经回滚
                log.warn(
                        "Outbox事件处理失败，eventId = {}，异常类型 = {}",
                        eventId,
                        processingFailureException.getClass().getName()
                );

                recordFailureSafely(
                        claim,
                        processingFailureException
                );
            }
        }

        // 不足一批则下轮从头检查，满一批则继续向后扫描
        afterEventId = eventIds.size() < BATCH_SIZE
                ? null
                : eventIds.getLast();

        log.info(
                "Outbox本轮结束，扫描={}，完成={}，跳过={}，处理异常={}",
                eventIds.size(),
                completedCount,
                skippedCount,
                failedCount
        );

    }


    /**
     * 记录失败结果，记录过程再次异常时不阻断本批其他事件
     */
    private void recordFailureSafely(
            OutboxProcessingClaim claim,
            RuntimeException processingFailure
    ) {
        String eventId = claim.eventId();
        try {
            boolean recorded = outboxEventFailureService.recordFailure(
                    claim,
                    processingFailure
            );

            if (!recorded) {
                log.debug(
                        "Outbox失败结果无需记录，尝试已结束或已被接管，eventId={}",
                        eventId
                );
            }
        } catch (RuntimeException recordingFailure) {
            log.error(
                    "Outbox失败结果保存异常，eventId={}，处理异常类型={}，记录异常类型={}",
                    eventId,
                    processingFailure.getClass().getName(),
                    recordingFailure.getClass().getName()
            );
        }
    }
}
