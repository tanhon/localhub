package com.localhub.outbox.job;

import com.localhub.outbox.mapper.OutboxTaskStatusMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;

/** 低频采集积压和 DEAD，记录每个任务的扫描进度。 */
@Component
public class OutboxTaskMonitor {

    private static final Logger log = LoggerFactory.getLogger(OutboxTaskMonitor.class);
    private static final int SAMPLE_INTERVAL_MS = 30_000;

    public enum Task { NOTIFICATION, PUBLICATION }

    private final OutboxTaskStatusMapper mapper;
    private final Clock clock;
    private final boolean notificationEnabled;
    private final boolean publicationEnabled;
    private final boolean consumptionMonitored;
    private final Progress notification = new Progress();
    private final Progress publication = new Progress();

    public OutboxTaskMonitor(OutboxTaskStatusMapper mapper, Clock clock,
                             @Value("${localhub.outbox.processing.enabled:true}") boolean notificationEnabled,
                             @Value("${localhub.outbox.publication.enabled:false}") boolean publicationEnabled,
                             @Value("${localhub.messaging.rabbitmq.enabled:false}") boolean rabbitEnabled,
                             @Value("${localhub.messaging.rabbitmq.allocation-consumer.enabled:false}") boolean consumerEnabled) {
        this.mapper = mapper;
        this.clock = clock;
        this.notificationEnabled = notificationEnabled;
        this.publicationEnabled = publicationEnabled && rabbitEnabled;
        this.consumptionMonitored = rabbitEnabled && (publicationEnabled || consumerEnabled);
    }

    public long roundStarted(Task task) {
        progress(task).roundStartedAt = clock.instant();
        return System.nanoTime();
    }

    public void roundFinished(Task task, long started) {
        Progress progress = progress(task);
        progress.lastRoundMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        progress.roundStartedAt = null;
    }

    public void scanned(Task task) {
        progress(task).lastScanSucceededAt = clock.instant();
    }

    @Scheduled(fixedDelay = SAMPLE_INTERVAL_MS, initialDelay = SAMPLE_INTERVAL_MS)
    public void sample() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (notificationEnabled) {
            sample(Task.NOTIFICATION, now);
        }
        if (publicationEnabled) {
            sample(Task.PUBLICATION, now);
        }
        if (consumptionMonitored) {
            sampleConsumption(now);
        }
    }

    private void sample(Task task, LocalDateTime now) {
        Progress progress = progress(task);
        LocalDateTime recentSince = now.minus(Duration.ofMillis(SAMPLE_INTERVAL_MS));
        try {
            var snapshot = task == Task.NOTIFICATION
                    ? mapper.selectNotificationStatus(now, recentSince)
                    : mapper.selectPublicationStatus(now, recentSince);
            log.info("Outbox任务快照 task={} lastScanSucceededAt={} roundStartedAt={} lastRoundMs={} "
                            + "pending={} due={} oldestDueEventAgeMs={} dead={} recentDeadStillPresent={} "
                            + "oldestPendingEventAgeMs={} oldestPendingEventId={} retrying={} retryingEventId={}",
                    task, progress.lastScanSucceededAt, progress.roundStartedAt, progress.lastRoundMs,
                    snapshot.pendingCount(), snapshot.dueCount(), ageMs(snapshot.oldestDueCreatedAt(), now),
                    snapshot.deadCount(), snapshot.recentDeadCount(), ageMs(snapshot.oldestPendingCreatedAt(), now),
                    snapshot.oldestPendingEventId(), snapshot.retryingCount(), snapshot.retryingEventId());
            if (snapshot.deadCount() > 0) {
                log.warn("Outbox任务有DEAD事件 task={} count={} deadEventId={}",
                        task, snapshot.deadCount(), snapshot.deadEventId());
            }
        } catch (RuntimeException failure) {
            log.warn("Outbox任务快照查询失败 task={} lastScanSucceededAt={} roundStartedAt={} lastRoundMs={} exceptionType={}",
                    task, progress.lastScanSucceededAt, progress.roundStartedAt,
                    progress.lastRoundMs, failure.getClass().getSimpleName());
        }
    }

    private void sampleConsumption(LocalDateTime now) {
        try {
            var snapshot = mapper.selectConsumptionStatus();
            if (snapshot == null) {
                snapshot = new OutboxTaskStatusMapper.ConsumptionSnapshot(0, null, null);
            }
            log.info("Outbox候补消费等待快照 confirmedPending={} oldestConfirmedWaitMs={} oldestEventId={}",
                    snapshot.pendingCount(), ageMs(snapshot.oldestConfirmedAt(), now), snapshot.oldestEventId());
        } catch (RuntimeException failure) {
            log.warn("Outbox候补消费等待快照查询失败 exceptionType={}", failure.getClass().getSimpleName());
        }
    }

    private static Long ageMs(LocalDateTime since, LocalDateTime now) {
        return since == null ? null : Math.max(0, Duration.between(since, now).toMillis());
    }

    private Progress progress(Task task) {
        return task == Task.NOTIFICATION ? notification : publication;
    }

    private static final class Progress {
        private volatile Instant lastScanSucceededAt;
        private volatile Instant roundStartedAt;
        private volatile Long lastRoundMs;
    }
}
