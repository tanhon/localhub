package com.localhub.outbox.job;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.localhub.outbox.mapper.OutboxTaskStatusMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class OutboxTaskMonitorTest {

    private static final Instant INSTANT = Instant.parse("2026-11-23T10:00:00Z");
    private static final LocalDateTime NOW = LocalDateTime.ofInstant(INSTANT, ZoneOffset.UTC);
    private static final LocalDateTime SINCE = NOW.minusSeconds(30);
    private final OutboxTaskStatusMapper mapper = mock(OutboxTaskStatusMapper.class);
    private final Logger logger = (Logger) LoggerFactory.getLogger(OutboxTaskMonitor.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void capture() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void release() {
        logger.detachAppender(logs);
        logs.stop();
    }

    @Test
    void sampleReportsScanAndAgeAndWarnsOnlyForTaskWithDeadRows() {
        var monitor = monitor(true, true);
        when(mapper.selectNotificationStatus(NOW, SINCE)).thenReturn(
                new OutboxTaskStatusMapper.Snapshot(4, 3, NOW.minusSeconds(7), 1, 1,
                        NOW.minusSeconds(10), "oldest-event", 2, "retry-event", "dead-event"));
        when(mapper.selectPublicationStatus(NOW, SINCE)).thenReturn(
                new OutboxTaskStatusMapper.Snapshot(0, 0, null, 0, 0, null, null, 0, null, null));
        long start = monitor.roundStarted(OutboxTaskMonitor.Task.NOTIFICATION);
        monitor.scanned(OutboxTaskMonitor.Task.NOTIFICATION);
        monitor.roundFinished(OutboxTaskMonitor.Task.NOTIFICATION, start);

        monitor.sample();

        assertTrue(hasLog(Level.INFO, "task=NOTIFICATION lastScanSucceededAt=" + INSTANT, "lastRoundMs=",
                "pending=4 due=3 oldestDueEventAgeMs=7000 dead=1 recentDeadStillPresent=1",
                "oldestPendingEventAgeMs=10000 oldestPendingEventId=oldest-event retrying=2 retryingEventId=retry-event"));
        assertTrue(hasLog(Level.INFO, "task=PUBLICATION lastScanSucceededAt=null",
                "pending=0 due=0 oldestDueEventAgeMs=null dead=0"));
        assertTrue(hasLog(Level.WARN, "task=NOTIFICATION count=1 deadEventId=dead-event"));
        assertTrue(logs.list.stream().filter(e -> e.getLevel() == Level.WARN).count() == 1);
    }

    @Test
    void unavailableSnapshotIsReportedAndNextPollCanRecover() {
        var monitor = monitor(true, false);
        when(mapper.selectNotificationStatus(NOW, SINCE))
                .thenThrow(new DataAccessResourceFailureException("fixture"))
                .thenReturn(new OutboxTaskStatusMapper.Snapshot(0, 0, null, 0, 0, null, null, 0, null, null));

        monitor.sample();
        assertTrue(hasLog(Level.WARN, "Outbox任务快照查询失败 task=NOTIFICATION",
                "exceptionType=DataAccessResourceFailureException"));
        monitor.sample();
        assertTrue(hasLog(Level.INFO, "task=NOTIFICATION", "pending=0 due=0"));
        verify(mapper, never()).selectPublicationStatus(any(), any());
        verify(mapper, never()).selectConsumptionStatus();
    }

    @Test
    void consumerOnlyReportsOldestConfirmedEventAndThenAnEmptyBacklog() {
        var monitor = new OutboxTaskMonitor(mapper, Clock.fixed(INSTANT, ZoneOffset.UTC),
                false, false, true, true);
        when(mapper.selectConsumptionStatus())
                .thenReturn(new OutboxTaskStatusMapper.ConsumptionSnapshot(2, "oldest-event", NOW.minusSeconds(12)))
                .thenReturn(null);

        monitor.sample();
        assertTrue(hasLog(Level.INFO, "confirmedPending=2 oldestConfirmedWaitMs=12000 oldestEventId=oldest-event"));
        monitor.sample();
        assertTrue(hasLog(Level.INFO, "confirmedPending=0 oldestConfirmedWaitMs=null oldestEventId=null"));
        verify(mapper, never()).selectPublicationStatus(any(), any());
    }

    private OutboxTaskMonitor monitor(boolean notification, boolean publication) {
        return new OutboxTaskMonitor(mapper, Clock.fixed(INSTANT, ZoneOffset.UTC),
                notification, publication, true, false);
    }

    private boolean hasLog(Level level, String... fragments) {
        return logs.list.stream().anyMatch(e -> e.getLevel() == level
                && java.util.Arrays.stream(fragments).allMatch(e.getFormattedMessage()::contains));
    }
}
