package com.localhub.waitlist.job;

import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayDeque;

import static com.localhub.waitlist.service.WaitlistMaintenanceService.CONTINUATION_BATCH_SIZE;
import static com.localhub.waitlist.service.WaitlistMaintenanceService.FIRST_BATCH_SIZE;

/**
 * 定期查找需结束候补的场次，实例由WaitlistSchedulingConfiguration注册
 */
public class WaitlistMaintenanceJob {
    private static final Logger log = LoggerFactory.getLogger(WaitlistMaintenanceJob.class);
    private static final int MAX_BATCHES_PER_ROUND = 100;
    private static final int MAX_RECORDS_PER_ROUND = MAX_BATCHES_PER_ROUND * FIRST_BATCH_SIZE;
    private long afterSessionId = 0L;

    private final WaitlistEntryMapper waitlistMapper;
    private final WaitlistMaintenanceService maintenanceService;
    private final Clock clock;

    public WaitlistMaintenanceJob(
            WaitlistEntryMapper waitlistMapper, WaitlistMaintenanceService maintenanceService, Clock clock) {
        this.waitlistMapper = waitlistMapper;
        this.maintenanceService = maintenanceService;
        this.clock = clock;
    }

    /**
     * 每轮只扫描一批场次，并保存位置供下一轮继续
     *
     * <p>按场次轮流执行独立的批次事务。满批场次移到队尾，用本轮剩余预算继续。</p>
     */
    @Scheduled(
            fixedDelayString =
                    "${localhub.waitlist.maintenance.interval-ms:30000}",
            initialDelayString =
                    "${localhub.waitlist.maintenance.interval-ms:30000}"
    )
    public void run() {
        try {
            LocalDateTime scanTime = LocalDateTime.now(clock);

            var sessionIds = waitlistMapper.selectSessionIdsNeedingSettlement(
                    afterSessionId, scanTime, MAX_BATCHES_PER_ROUND);

            // 扫描到末尾，下一次从起始位置开始
            if (sessionIds.isEmpty()) {
                afterSessionId = 0L;
                return;
            }

            var queue = new ArrayDeque<>(sessionIds);
            int updated = 0;
            int batches = 0;
            int remainingRecords = MAX_RECORDS_PER_ROUND;
            while (batches < MAX_BATCHES_PER_ROUND && remainingRecords > 0 && !queue.isEmpty()) {
                Long sessionId = queue.removeFirst();
                // 初始场次都在续批之前。首轮遍历给每个场次相同的小批次额度。
                int requested = batches < sessionIds.size() ? FIRST_BATCH_SIZE : CONTINUATION_BATCH_SIZE;
                int limit = Math.min(requested, remainingRecords);
                batches++;
                remainingRecords -= limit;
                try {
                    int affected = maintenanceService.settleSession(sessionId, limit);
                    updated += affected;
                    if (affected == limit) {
                        queue.addLast(sessionId);
                    }
                } catch (RuntimeException exception) {
                    log.error("候补处理异常，sessionId={}，保留记录等待下轮重试", sessionId, exception);
                }
            }

            // 不足一批说明本次扫描已到末尾，下一轮从头检查
            if (sessionIds.size() < MAX_BATCHES_PER_ROUND) {
                afterSessionId = 0L;
            } else {
                // 查询满一批，下一轮从本批最后一个场次之后继续
                afterSessionId = sessionIds.getLast();
            }

            if (updated > 0) {
                log.info(
                        "候补终态处理完成，本轮场次数={}，批次数={}，更新记录数={}，下轮游标={}",
                        sessionIds.size(),
                        batches,
                        updated,
                        afterSessionId
                );
            }
        } catch (RuntimeException exception) {
            // 查询失败时保留原扫描位置，下一轮从同一位置重新查询
            log.error(
                    "候补清理扫描异常，afterSessionId={}，等待下轮重试",
                    afterSessionId,
                    exception
            );
        }
    }
}
