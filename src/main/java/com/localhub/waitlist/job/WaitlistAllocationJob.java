package com.localhub.waitlist.job;

import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 定期分配候补名额，每轮限制工作量，实例由独立配置类注册
 */
public class WaitlistAllocationJob {
    private static final Logger log = LoggerFactory.getLogger(WaitlistAllocationJob.class);

    // 每轮最多查询20个候选场次
    private static final int SESSION_BATCH_SIZE = 20;

    // 每个场次本轮最多尝试转正5次
    private static final int MAX_ATTEMPTS_PRE_SESSION = 5;

    private final WaitlistEntryMapper waitlistMapper;
    private final WaitlistAllocationService allocationService;
    private final Clock clock;

    // 保存跨轮扫描的位置，默认初始从0开始
    private long afterSessionId = 0L;

    /**
     * 注入任务需要的真实依赖
     *
     * @param waitlistMapper    查询候选场次
     * @param allocationService 执行单次转正
     * @param clock             当前时间来源
     */
    public WaitlistAllocationJob(
            WaitlistEntryMapper waitlistMapper,
            WaitlistAllocationService allocationService,
            Clock clock) {

        this.waitlistMapper = waitlistMapper;
        this.allocationService = allocationService;
        this.clock = clock;
    }

    /**
     * 每轮只查询一批场次，单个场次失败不阻断其他场次
     *
     * <p>Job不加事务，每次转正通过独立Service事务提交或回滚</p>
     */
    @Scheduled(
            initialDelayString =
                    "${localhub.waitlist.allocation.interval-ms:5000}",
            fixedDelayString =
                    "${localhub.waitlist.allocation.interval-ms:5000}"
    )
    public void run() {
        try {
            // 本轮只查询一次，不使用while继续查询下一批
            LocalDateTime now = LocalDateTime.now(clock);

            List<Long> sessionIds =
                    waitlistMapper.selectSessionIdsForAllocation(
                            afterSessionId,
                            now,
                            SESSION_BATCH_SIZE
                    );

            // 已经扫描到末尾，下一轮从头开始
            if (sessionIds.isEmpty()) {
                afterSessionId = 0L;
                return;
            }

            int successCount = 0;
            for (Long sessionId : sessionIds) {
                // 当前场次最多尝试处理5次
                for (int attempt = 0; attempt < MAX_ATTEMPTS_PRE_SESSION; attempt++) {
                    try {
                        boolean allocated = allocationService
                                .allocateOne(sessionId);

                        // 暂时不能处理的，直接结束等待下轮重试
                        if (!allocated) {
                            break;
                        }

                        successCount++;
                    } catch (RuntimeException e) {
                        log.error("候补转正异常，sessionId={}，保留资格等待后续重试",
                                sessionId,
                                e
                        );

                        // 不在当前场次无限重试，继续处理其他场次
                        break;
                    }
                }
            }

            // 更新扫描位置，失败场次也不会挡住后面的场次处理
            if (sessionIds.size() < SESSION_BATCH_SIZE) {
                afterSessionId = 0L;
            } else {
                afterSessionId = sessionIds.getLast();
            }

            if (successCount > 0) {
                log.info(
                        "候补转正完成，本轮场次数={}，成功人数={}，下轮游标={}",
                        sessionIds.size(),
                        successCount,
                        afterSessionId
                );
            }
        } catch (RuntimeException e) {
            // 查询失败保留当前扫描位置，等待下一轮
            log.error("候补转正扫描异常，afterSessionId={}，等待下轮重试",
                    afterSessionId,
                    e
            );
        }
    }


}
