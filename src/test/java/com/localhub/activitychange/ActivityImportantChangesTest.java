package com.localhub.activitychange;

import com.localhub.activity.domain.*;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.impl.ActivityServiceImpl;
import com.localhub.activity.service.PublicActivityDetailCache;
import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activitychange.domain.*;
import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.activitychange.service.impl.ActivityChangeServiceImpl;
import com.localhub.activitysession.domain.*;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.activitysession.service.impl.ActivitySessionServiceImpl;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.common.exception.*;
import com.localhub.outbox.domain.*;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.ActivityChangedPayload;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.venue.domain.*;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.venue.service.impl.VenueServiceImpl;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 检查重要变更的业务分支，真实事务提交和行锁另由ActivityChangesIT验证 */
class ActivityImportantChangesTest {
    private final Clock clock = Clock.fixed(
            Instant.parse("2026-11-03T02:00:00.123Z"),
            ZoneId.of("Asia/Shanghai")
    );
    private final LocalDateTime now = LocalDateTime.now(clock);
    private final JsonMapper json = JsonMapper.builder().build();
    private final ActivityMapper activities = mock(ActivityMapper.class);
    private final ActivitySessionMapper sessions = mock(ActivitySessionMapper.class);
    private final VenueMapper venues = mock(VenueMapper.class);
    private final ActivityChangeMapper changes = mock(ActivityChangeMapper.class);
    private final OutboxEventMapper events = mock(OutboxEventMapper.class);
    private final ReservationOrderMapper orders = mock(ReservationOrderMapper.class);
    private final WaitlistEntryMapper waitlists = mock(WaitlistEntryMapper.class);
    private final ActivityChangeServiceImpl recorder = new ActivityChangeServiceImpl(
            changes,
            events,
            venues,
            json,
            clock
    );
    private final ActivityServiceImpl activityService = new ActivityServiceImpl(
            activities,
            mock(ActivityCategoryMapper.class),
            venues,
            sessions,
            orders,
            waitlists,
            clock,
            recorder,
            mock(PublicActivityDetailCache.class),
            mock(PublicActivityDetailSnapshot.class)
    );
    private final ActivitySessionServiceImpl sessionService =
            new ActivitySessionServiceImpl(
                    sessions,
                    activities,
                    orders,
                    waitlists,
                    clock,
                    recorder,
                    mock(PublicActivityDetailSnapshot.class)
            );
    private final Activity activity = new Activity();
    private ActivitySession first;
    private ActivitySession second;

    @BeforeEach
    void prepare() {
        activity.setId(10L);
        activity.setTitle("摄影活动");
        activity.setVenueId(20L);
        activity.setCategoryId(1L);
        activity.setStatus(ActivityStatus.PUBLISHED);
        activity.setSummary("简介");
        first = session(30L);
        second = session(31L);
        when(activities.selectByIdForUpdate(10L)).thenReturn(activity);
        when(activities.selectByIdForShare(10L)).thenReturn(activity);
        when(sessions.selectAllByActivityId(10L)).thenReturn(List.of(
                first,
                second
        ));
        when(sessions.selectByIdForUpdate(
                10L,
                30L
        )).thenReturn(first);
        when(venues.selectById(20L)).thenReturn(venue(
                20L,
                "A馆"
        ));
        when(venues.selectById(21L)).thenReturn(venue(
                21L,
                "B馆"
        ));
        when(venues.selectByIdForShare(21L)).thenReturn(venue(
                21L,
                "B馆"
        ));
        when(activities.updateEditableFields(
                any(),
                any()
        )).thenReturn(1);
        when(sessions.updateScheduledSession(
                any(),
                anyBoolean()
        )).thenReturn(1);
        when(sessions.updateLocationForRelocation(
                anyLong(),
                anyLong(),
                nullable(String.class),
                any()
        )).thenReturn(1);
        when(changes.selectRecipients(
                anyLong(),
                nullable(Long.class),
                any()
        )).thenReturn(List.of(
                7L,
                8L,
                7L
        ));
        when(changes.insert(any(ActivityChange.class))).thenAnswer(call -> {
            ((ActivityChange) call.getArgument(0)).setId(100L);
            return 1;
        });
        when(events.insert(any(OutboxEvent.class))).thenReturn(1);
    }

    @Test
    void rename_shouldCaptureBeforeAfterAndOneEventPerUser() {
        rename(
                "  新摄影活动  ",
                "  调整主题  "
        );
        var change = capturedChange();
        assertEquals(
                99L,
                change.getOperatorId()
        );
        assertEquals(
                "调整主题",
                change.getReason()
        );
        assertEquals(
                "摄影活动",
                snapshot(change.getBeforeData()).title()
        );
        assertEquals(
                "新摄影活动",
                snapshot(change.getAfterData()).title()
        );
        assertEquals(
                LocalDateTime.ofInstant(
                        clock.instant(),
                        ZoneOffset.UTC
                ),
                change.getOccurredAt()
        );
        var eventCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(
                events,
                times(2)
        ).insert(eventCaptor.capture());
        assertEquals(
                Set.of(
                        "ACTIVITY_CHANGED:100:7",
                        "ACTIVITY_CHANGED:100:8"
                ),
                new HashSet<>(eventCaptor.getAllValues().stream().map(OutboxEvent::getDedupKey).toList())
        );
        var payload = json.readValue(
                eventCaptor.getValue().getPayload(),
                ActivityChangedPayload.class
        );
        assertEquals(
                100L,
                payload.changeId()
        );
        var order = inOrder(
                sessions,
                activities,
                changes,
                events
        );
        order.verify(activities).selectByIdForUpdate(10L);
        order.verify(sessions).selectAllByActivityId(10L);
        order.verify(changes).selectRecipients(
                eq(10L),
                isNull(),
                any()
        );
        order.verify(activities).updateEditableFields(
                any(),
                any()
        );
        order.verify(changes).insert(any(ActivityChange.class));
        order.verify(
                events,
                times(2)
        ).insert(any(OutboxEvent.class));
    }

    @Test
    void sameNormalizedName_shouldNotWriteChangeOrEvent() {
        rename(
                " 摄影活动 ",
                null
        );
        verifyNoInteractions(
                changes,
                events
        );
        verify(
                activities,
                never()
        ).updateEditableFields(
                any(),
                any()
        );
    }

    @Test
    void noRecipients_shouldStillPreserveChange() {
        when(changes.selectRecipients(
                anyLong(),
                nullable(Long.class),
                any()
        )).thenReturn(List.of());
        rename(
                "新名称",
                "名称调整"
        );
        assertNotNull(capturedChange());
        verifyNoInteractions(events);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void importantChange_shouldRequireReason(String reason) {
        assertEquals(
                ErrorCode.BAD_REQUEST,
                assertThrows(
                        BusinessException.class,
                        () -> rename(
                                "新名称",
                                reason
                        )
                ).getErrorCode()
        );
        verify(
                changes,
                never()
        ).insert(any(ActivityChange.class));
    }

    @Test
    void missingOperator_shouldNotSilentlyCreateUnauditedChange() {
        assertEquals(
                ErrorCode.UNAUTHORIZED,
                assertThrows(
                        BusinessException.class,
                        () -> activityService.updateActivity(
                                10L,
                                new UpdateActivityRequest(
                                        null,
                                        null,
                                        "新名称",
                                        null,
                                        null,
                                        null,
                                        "原因",
                                        null
                                )
                        )
                )
                        .getErrorCode()
        );
    }

    @Test
    void relocation_shouldRequireExactSessionMappingAndAcceptExplicitNull() {
        Map<Long, String> locations = new HashMap<>();
        locations.put(
                30L,
                " B馆301 "
        );
        locations.put(
                31L,
                null
        );
        activityService.updateActivity(
                10L,
                relocation(locations),
                99L
        );
        assertEquals(
                21L,
                activity.getVenueId()
        );
        assertEquals(
                "B馆301",
                first.getLocationDetail()
        );
        assertNull(second.getLocationDetail());
        verify(
                events,
                times(2)
        ).insert(any(OutboxEvent.class));
        assertEquals(
                "A馆",
                snapshot(capturedChange().getBeforeData()).venue().name()
        );
        assertEquals(
                "B馆",
                snapshot(capturedChange().getAfterData()).venue().name()
        );
    }

    @Test
    void relocation_shouldRejectMissingOrUnrelatedSession() {
        assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        10L,
                        relocation(Map.of(
                                30L,
                                "301"
                        )),
                        99L
                )
        );
        assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        10L,
                        relocation(Map.of(
                                30L,
                                "301",
                                31L,
                                "302",
                                999L,
                                "别的场次"
                        )),
                        99L
                )
        );
        verify(
                activities,
                never()
        ).updateEditableFields(
                any(),
                any()
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivitySessionStatus.class, names = {"SCHEDULED", "CANCELLING"})
    void relocation_shouldRejectStartedOrCancellingSession(ActivitySessionStatus state) {
        first.setStatus(state);
        first.setStartTime(now);
        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> activityService.updateActivity(
                                10L,
                                relocation(Map.of(
                                        30L,
                                        "301",
                                        31L,
                                        "302"
                                )),
                                99L
                        )
                )
                        .getErrorCode()
        );
    }

    @Test
    void relocation_shouldRejectDisabledVenue() {
        var disabled = venue(
                21L,
                "B馆"
        );
        disabled.setStatus(VenueStatus.DISABLED);
        when(venues.selectByIdForShare(21L)).thenReturn(disabled);
        assertThrows(
                BusinessException.class,
                () -> activityService.updateActivity(
                        10L,
                        relocation(Map.of(
                                30L,
                                "301",
                                31L,
                                "302"
                        )),
                        99L
                )
        );
        verifyNoInteractions(
                changes,
                events
        );
    }

    @Test
    void rescheduleAfterBookingClosed_shouldKeepWindowCapacityAndPendingStateUntouched() {
        first.setBookingEndTime(now.minusHours(1));
        when(orders.countConfirmedBySessionId(30L)).thenReturn(2L);
        var originalDeadline = first.getBookingEndTime();
        sessionService.updateSession(
                10L,
                30L,
                update(
                        first.getStartTime().plusHours(2),
                        "新位置"
                ),
                99L
        );
        assertEquals(
                originalDeadline,
                first.getBookingEndTime()
        );
        assertEquals(
                3,
                first.getRemainingCapacity()
        );
        assertEquals(
                5,
                first.getCapacity()
        );
        verify(
                waitlists,
                never()
        ).expireWaitingBySessionId(
                anyLong(),
                any()
        );
        verify(changes).selectRecipients(
                eq(10L),
                eq(30L),
                any()
        );
        assertEquals(
                30L,
                capturedChange().getSessionId()
        );
    }

    @Test
    void reschedule_shouldRejectReopeningAndMovingBeforeOriginalDeadline() {
        var reopen = new UpdateActivitySessionRequest(
                first.getStartTime(),
                first.getEndTime(),
                first.getBookingStartTime(),
                first.getBookingEndTime().plusHours(1),
                first.getLocationDetail(),
                5,
                "重开尝试"
        );
        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> sessionService.updateSession(
                                10L,
                                30L,
                                reopen,
                                99L
                        )
                ).getErrorCode()
        );
        assertEquals(
                ErrorCode.BAD_REQUEST,
                assertThrows(
                        BusinessException.class,
                        () -> sessionService.updateSession(
                                10L,
                                30L,
                                update(
                                        first.getBookingEndTime().minusMinutes(1),
                                        "位置"
                                ),
                                99L
                        )
                ).getErrorCode()
        );
    }

    @Test
    void sessionAlreadyStarted_shouldNotAllowMovingItBackToFuture() {
        first.setStartTime(now);
        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> sessionService.updateSession(
                                10L,
                                30L,
                                update(
                                        now.plusDays(1),
                                        "位置"
                                ),
                                99L
                        )
                ).getErrorCode()
        );
    }

    @Test
    void unchangedSession_shouldNotCreateEventsOrRefillCapacity() {
        sessionService.updateSession(
                10L,
                30L,
                new UpdateActivitySessionRequest(
                        first.getStartTime(),
                        first.getEndTime(),
                        first.getBookingStartTime(),
                        first.getBookingEndTime(),
                        " 201 ",
                        5,
                        null
                ),
                99L
        );
        verifyNoInteractions(
                changes,
                events
        );
        assertEquals(
                3,
                first.getRemainingCapacity()
        );
    }

    @Test
    void eventInsertFailure_shouldPropagateForOuterTransactionToRollback() {
        when(events.insert(any(OutboxEvent.class))).thenReturn(0);
        assertThrows(
                BusinessException.class,
                () -> rename(
                        "新名称",
                        "原因"
                )
        );
    }

    @Test
    void venueCatalog_shouldRejectCriticalEditButAllowContactChange() {
        var existingVenue = venue(20L, "A馆");
        existingVenue.setDescription("原介绍");
        when(venues.selectByIdForUpdate(20L)).thenReturn(existingVenue);
        when(venues.hasPublishedReferences(20L)).thenReturn(true);
        when(venues.updateDetails(any(Venue.class))).thenReturn(1);
        var service = new VenueServiceImpl(venues);
        assertThrows(
                BusinessException.class,
                () -> service.updateVenue(
                        20L,
                        new UpdateVenueRequest(
                                "新A馆",
                                "杭州",
                                null,
                                "路1号",
                                "介绍",
                                "10086"
                        )
                )
        );
        var response = service.updateVenue(
                20L,
                new UpdateVenueRequest(
                        "A馆",
                        "杭州",
                        null,
                        "路1号",
                        null,
                        "10086"
                )
        );
        var captor = ArgumentCaptor.forClass(Venue.class);
        verify(venues).updateDetails(captor.capture());
        assertNull(captor.getValue().getDescription());
        assertNull(response.description());
    }

    @Test
    void summaryOnly_shouldNotReadSessionsOrRegisterImportantChange() {
        activityService.updateActivity(
                10L,
                new UpdateActivityRequest(
                        null,
                        null,
                        null,
                        "只调整简介",
                        null,
                        null,
                        null,
                        null
                ),
                7L
        );
        verify(activities).selectByIdForUpdate(10L);
        verify(sessions, never()).selectAllByActivityId(anyLong());
        verify(changes, never()).insert(any(ActivityChange.class));
        verify(events, never()).insert(any(OutboxEvent.class));
    }

    private void rename(
            String title,
            String reason
    ) {
        activityService.updateActivity(
                10L,
                new UpdateActivityRequest(
                        null,
                        null,
                        title,
                        null,
                        null,
                        null,
                        reason,
                        null
                ),
                99L
        );
    }

    private UpdateActivityRequest relocation(Map<Long, String> locations) {
        return new UpdateActivityRequest(
                null,
                21L,
                null,
                null,
                null,
                null,
                "场馆调整",
                locations
        );
    }

    private UpdateActivitySessionRequest update(
            LocalDateTime start,
            String location
    ) {
        return new UpdateActivitySessionRequest(
                start,
                start.plusHours(2),
                first.getBookingStartTime(),
                first.getBookingEndTime(),
                location,
                5,
                "安排调整"
        );
    }

    private ActivitySession session(long id) {
        var s = new ActivitySession();
        s.setId(id);
        s.setActivityId(10L);
        s.setStatus(ActivitySessionStatus.SCHEDULED);
        s.setStartTime(now.plusDays(2));
        s.setEndTime(now.plusDays(2).plusHours(2));
        s.setBookingStartTime(now.minusDays(1));
        s.setBookingEndTime(now.plusDays(1));
        s.setLocationDetail("201");
        s.setCapacity(5);
        s.setRemainingCapacity(3);
        return s;
    }

    private Venue venue(
            long id,
            String name
    ) {
        var v = new Venue();
        v.setId(id);
        v.setName(name);
        v.setCity("杭州");
        v.setAddress("路1号");
        v.setStatus(VenueStatus.ENABLED);
        return v;
    }

    private ActivityChange capturedChange() {
        var captor = ArgumentCaptor.forClass(ActivityChange.class);
        verify(changes).insert(captor.capture());
        return captor.getValue();
    }

    private ActivityChangeSnapshot snapshot(String value) {
        return json.readValue(
                value,
                ActivityChangeSnapshot.class
        );
    }
}
