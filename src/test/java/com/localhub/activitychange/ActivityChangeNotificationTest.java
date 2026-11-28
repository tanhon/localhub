package com.localhub.activitychange;

import com.localhub.activitychange.domain.*;
import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.notification.service.NotificationService;
import com.localhub.notification.service.impl.NotificationServiceImpl;
import com.localhub.outbox.domain.*;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ActivityChangedPayload;
import com.localhub.outbox.payload.WaitlistSuccessPayload;
import com.localhub.outbox.service.impl.OutboxEventProcessingServiceImpl;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 通知消费使用历史记录和业务时间，不因处理延迟改变接收人或显示为新近事实 */
class ActivityChangeNotificationTest {
    private static final OutboxProcessingClaim CLAIM = new OutboxProcessingClaim(
            "event", "85dc6a8e-0d1c-407c-ac75-979edb5a5965");
    private final JsonMapper json = JsonMapper.builder().build();
    private final Clock clock = Clock.fixed(
            Instant.parse("2026-11-03T04:00:00Z"),
            ZoneId.of("Asia/Shanghai")
    );
    private final LocalDateTime occurredAt = LocalDateTime.of(
            2026,
            11,
            3,
            2,
            0
    );
    private final ActivityChangeMapper changes = mock(ActivityChangeMapper.class);
    private final OutboxEventMapper events = mock(OutboxEventMapper.class);
    private final NotificationMapper mapper = mock(NotificationMapper.class);
    private final NotificationServiceImpl notifications = new NotificationServiceImpl(
            mapper,
            clock
    );
    private final OutboxEventProcessingServiceImpl processor =
            new OutboxEventProcessingServiceImpl(
                    events,
                    notifications,
                    json,
                    clock,
                    changes
            );

    @Test
    void consumer_shouldCreateActivityLinkedNoticeAndCompleteEvent() {
        var event = event();
        var change = change(30L);
        when(events.selectByIdForUpdate("event")).thenReturn(event);
        when(events.markProcessingDone(
                eq(CLAIM),
                any()
        )).thenReturn(1);
        when(changes.selectById(100L)).thenReturn(change);
        when(mapper.insert(any(Notification.class))).thenReturn(1);
        assertTrue(processor.processOne(CLAIM));
        var notice = capture();
        assertEquals(
                "ACTIVITY",
                notice.getBizType()
        );
        assertEquals(
                10L,
                notice.getBizId()
        );
        assertEquals(
                7L,
                notice.getUserId()
        );
        assertEquals(
                "ACTIVITY_CHANGED:100:7",
                notice.getDedupKey()
        );
        assertEquals(
                occurredAt,
                notice.getOccurredAt()
        );
        assertEquals(
                LocalDateTime.now(clock),
                notice.getCreatedAt()
        );
        assertTrue(notice.getContent().contains("场次#30"));
        assertTrue(notice.getContent().contains("原开始时间"));
        assertTrue(notice.getContent().contains("历史变更记录"));
        verify(changes).selectById(100L);
        verifyNoMoreInteractions(changes);
        var ordered = inOrder(
                mapper,
                events
        );
        ordered.verify(mapper).insert(any(Notification.class));
        ordered.verify(events).markProcessingDone(
                eq(CLAIM),
                any()
        );
    }

    @Test
    void eventRegisteredEarlier_shouldKeepReceiverEvenIfBusinessHasSinceChanged() {
        // 消费依赖只有事件、变更记录和通知，不重新查询预约或候补表
        var service = mock(NotificationService.class);
        var consumer = new OutboxEventProcessingServiceImpl(
                events,
                service,
                json,
                clock,
                changes
        );
        when(events.selectByIdForUpdate("event")).thenReturn(event());
        when(changes.selectById(100L)).thenReturn(change(null));
        when(events.markProcessingDone(
                eq(CLAIM),
                any()
        )).thenReturn(1);
        assertTrue(consumer.processOne(CLAIM));
        verify(service).createActivityChanged(
                eq(7L),
                any(),
                eq("新名称"),
                eq(List.of("TITLE")),
                isNull()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong-key", "unknown-field", "no-session"})
    void corruptRecord_shouldNotMarkDone(String problem) {
        var event = event();
        var change = change(30L);
        if (problem.equals("wrong-key")) event.setDedupKey("ACTIVITY_CHANGED:100:8");
        if (problem.equals("unknown-field")) change.setChangedFields("[\"UNKNOWN\"]");
        if (problem.equals("no-session")) change.setSessionId(999L);
        when(events.selectByIdForUpdate("event")).thenReturn(event);
        when(changes.selectById(100L)).thenReturn(problem.equals("missing") ? null : change);
        assertThrows(
                BusinessException.class,
                () -> processor.processOne(CLAIM)
        );
        verify(
                events,
                never()
        ).markProcessingDone(
                any(),
                any()
        );
    }

    @Test
    void duplicateDelivery_shouldKeepExistingReadStateAndContent() {
        var existing = new Notification();
        existing.setUserId(7L);
        existing.setBizType("ACTIVITY");
        existing.setBizId(10L);
        existing.setType("ACTIVITY_CHANGED");
        existing.setIsRead(1);
        existing.setContent("原通知");
        when(mapper.selectOne(any())).thenReturn(existing);
        notifications.createActivityChanged(
                7L,
                change(null),
                "新名称",
                List.of("TITLE"),
                null
        );
        assertEquals(
                1,
                existing.getIsRead()
        );
        assertEquals(
                "原通知",
                existing.getContent()
        );
        verify(
                mapper,
                never()
        ).insert(any(Notification.class));
    }

    @Test
    void delayedSuccess_shouldUseOriginalOutboxTimeNotProcessingTime() {
        var event = event();
        event.setEventType(OutboxEventType.WAITLIST_SUCCESS);
        event.setDedupKey("WAITLIST_SUCCESS:50");
        event.setPayload(json.writeValueAsString(new WaitlistSuccessPayload(
                7L,
                50L,
                60L,
                "旧名称"
        )));
        when(events.selectByIdForUpdate("event")).thenReturn(event);
        when(events.markProcessingDone(
                eq(CLAIM),
                any()
        )).thenReturn(1);
        when(mapper.insert(any(Notification.class))).thenReturn(1);
        assertTrue(processor.processOne(CLAIM));
        var notification = capture();
        assertEquals(
                occurredAt,
                notification.getOccurredAt()
        );
        assertTrue(notification.getContent().contains("旧名称"));
    }

    @Test
    void response_shouldExposeBusinessTimeInShanghaiWithoutChangingCreatedTime() {
        var notification = new Notification();
        notification.setId(1L);
        notification.setOccurredAt(occurredAt);
        notification.setCreatedAt(LocalDateTime.now(clock));
        var query = new NotificationQuery(
                null,
                1,
                10
        );
        when(mapper.countForUser(
                7L,
                query
        )).thenReturn(1L);
        when(mapper.selectPageForUser(
                7L,
                query,
                0L
        )).thenReturn(List.of(notification));
        var result = notifications.listNotifications(
                7L,
                query
        ).records().getFirst();
        assertEquals(
                occurredAt.plusHours(8),
                result.occurredAt()
        );
        assertEquals(
                notification.getCreatedAt(),
                result.createdAt()
        );
    }

    private Notification capture() {
        var captor = ArgumentCaptor.forClass(Notification.class);
        verify(mapper).insert(captor.capture());
        return captor.getValue();
    }

    private OutboxEvent event() {
        var e = new OutboxEvent();
        e.setId("event");
        e.setEventType(OutboxEventType.ACTIVITY_CHANGED);
        e.setDedupKey("ACTIVITY_CHANGED:100:7");
        e.setPayload(json.writeValueAsString(new ActivityChangedPayload(
                100L,
                7L
        )));
        e.setStatus(OutboxEventStatus.PENDING);
        e.setCreatedAt(occurredAt);
        e.setNextRetryAt(occurredAt);
        e.setProcessingAttemptId(CLAIM.attemptId());
        e.setProcessingLeaseUntil(LocalDateTime.ofInstant(clock.instant().plusSeconds(30), ZoneOffset.UTC));
        return e;
    }

    private ActivityChange change(Long sessionId) {
        var before = new ActivityChangeSnapshot(
                "旧名称",
                null,
                List.of(
                        new ActivityChangeSnapshot.SessionInfo(
                                30L,
                                occurredAt.plusDays(2),
                                occurredAt.plusDays(2).plusHours(1),
                                "201"
                        ))
        );
        var after = new ActivityChangeSnapshot(
                "新名称",
                null,
                before.sessions()
        );
        var c = new ActivityChange();
        c.setId(100L);
        c.setActivityId(10L);
        c.setSessionId(sessionId);
        c.setOccurredAt(occurredAt);
        c.setBeforeData(json.writeValueAsString(before));
        c.setAfterData(json.writeValueAsString(after));
        c.setChangedFields("[\"TITLE\"]");
        return c;
    }
}
