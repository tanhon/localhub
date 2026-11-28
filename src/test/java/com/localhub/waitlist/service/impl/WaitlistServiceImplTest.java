package com.localhub.waitlist.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.dto.WaitlistListItemResponse;
import com.localhub.waitlist.mapper.model.WaitlistListRow;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WaitlistServiceImplTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-12T10:00:00Z"),
            ZoneOffset.UTC
    );
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final CreateWaitlistRequest REQUEST = new CreateWaitlistRequest(100L);

    @Mock
    private AccountWriteGuard accountWriteGuard;
    @Mock private ActivitySessionMapper sessionMapper;
    @Mock private ActivityMapper activityMapper;
    @Mock private ReservationOrderMapper orderMapper;
    @Mock private WaitlistEntryMapper waitlistMapper;
    private WaitlistServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WaitlistServiceImpl(
                accountWriteGuard,
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper,
                CLOCK
        );
    }

    @Test
    void listWaitlists_shouldMapDisplayFieldsAndPaginate() {
        var query = new WaitlistQuery(
                WaitlistStatus.FAILED,
                2,
                10
        );
        var row = new WaitlistListRow();
        row.setId(500L);
        row.setSessionId(100L);
        row.setActivityId(10L);
        row.setActivityTitle("城市音乐会");
        row.setVenueName("文化中心");
        row.setStartTime(NOW.plusDays(2));
        row.setEndTime(NOW.plusDays(2).plusHours(2));
        row.setStatus(WaitlistStatus.FAILED);
        row.setJoinedAt(NOW.minusDays(1));
        row.setProcessedAt(NOW);
        row.setFailureReason("场次已取消");
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(11L);
        when(waitlistMapper.selectPageForUser(
                1L,
                query,
                10L
        )).thenReturn(List.of(row));

        var response = service.listWaitlists(
                1L,
                query
        );

        assertEquals(
                11,
                response.total()
        );
        assertEquals(
                2,
                response.totalPages()
        );
        assertEquals(
                2,
                response.pageNum()
        );
        assertEquals(
                10,
                response.pageSize()
        );
        assertEquals(
                new WaitlistListItemResponse(
                        500L,
                        100L,
                        10L,
                        "城市音乐会",
                        "文化中心",
                        row.getStartTime(),
                        row.getEndTime(),
                        WaitlistStatus.FAILED,
                        row.getJoinedAt(),
                        NOW,
                        null,
                        "场次已取消",
                        null
                ),
                response.records().getFirst()
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper
        );
    }

    @ParameterizedTest
    @MethodSource("waitingHintCases")
    void listWaitlists_shouldDescribeWaitingEligibilityWithoutChangingStatus(
            LocalDateTime bookingEndTime,
            LocalDateTime startTime,
            String expectedHint
    ) {
        var query = new WaitlistQuery(
                WaitlistStatus.WAITING,
                1,
                10
        );
        var row = waitingListRow(
                bookingEndTime,
                startTime
        );
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(1L);
        when(waitlistMapper.selectPageForUser(
                1L,
                query,
                0L
        )).thenReturn(List.of(row));

        var response = service.listWaitlists(
                1L,
                query
        ).records().getFirst();

        assertAll(
                () -> assertEquals(
                        WaitlistStatus.WAITING,
                        response.status()
                ),
                () -> assertEquals(
                        expectedHint,
                        response.statusHint()
                ),
                () -> assertNull(response.processedAt()),
                () -> assertNull(response.reservationOrderId()),
                () -> assertEquals(
                        WaitlistStatus.WAITING,
                        row.getStatus()
                ),
                () -> assertNull(row.getProcessedAt()),
                () -> assertEquals(
                        bookingEndTime,
                        row.getBookingEndTime()
                ),
                () -> assertEquals(
                        startTime,
                        row.getStartTime()
                )
        );
        // 展示提示只依赖这次列表查询，不逐条查询场次，也不更新候补状态
        verify(waitlistMapper).countForUser(
                1L,
                query
        );
        verify(waitlistMapper).selectPageForUser(
                1L,
                query,
                0L
        );
        verifyNoMoreInteractions(waitlistMapper);
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper
        );
    }

    private static Stream<Arguments> waitingHintCases() {
        String closed = "候补已截止";
        String unavailable = "场次时间信息暂不可用，请稍后刷新";
        return Stream.of(
                Arguments.of(
                        NOW.plusNanos(1),
                        NOW.plusDays(1),
                        null
                ),
                Arguments.of(
                        NOW,
                        NOW.plusDays(1),
                        closed
                ),
                Arguments.of(
                        NOW.minusNanos(1),
                        NOW.plusDays(1),
                        closed
                ),
                Arguments.of(
                        NOW.plusDays(1),
                        NOW,
                        closed
                ),
                Arguments.of(
                        NOW.plusDays(1),
                        NOW.minusNanos(1),
                        closed
                ),
                Arguments.of(
                        NOW.minusHours(1),
                        NOW.minusMinutes(1),
                        closed
                ),
                Arguments.of(
                        null,
                        NOW.plusDays(1),
                        unavailable
                ),
                Arguments.of(
                        NOW.plusDays(1),
                        null,
                        unavailable
                ),
                Arguments.of(
                        null,
                        null,
                        unavailable
                ),
                // 一个已知时间已经到期时，即使另一个时间缺失，也能确定不能再转正
                Arguments.of(
                        null,
                        NOW,
                        closed
                ),
                Arguments.of(
                        NOW,
                        null,
                        closed
                )
        );
    }

    @ParameterizedTest
    @EnumSource(value = WaitlistStatus.class, names = {"SUCCESS", "FAILED", "CANCELLED", "EXPIRED"})
    void listWaitlists_shouldPreserveTerminalHistoryAfterDeadline(WaitlistStatus status) {
        var query = new WaitlistQuery(
                status,
                1,
                10
        );
        var row = waitingListRow(
                NOW.minusHours(2),
                NOW.minusHours(1)
        );
        row.setStatus(status);
        row.setProcessedAt(NOW.minusDays(1));
        row.setReservationOrderId(status == WaitlistStatus.SUCCESS ? 600L : null);
        row.setFailureReason(status == WaitlistStatus.FAILED ? "场次已取消" : null);
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(1L);
        when(waitlistMapper.selectPageForUser(
                1L,
                query,
                0L
        )).thenReturn(List.of(row));

        var response = service.listWaitlists(
                1L,
                query
        ).records().getFirst();

        assertAll(
                () -> assertEquals(
                        status,
                        response.status()
                ),
                () -> assertNull(response.statusHint()),
                () -> assertEquals(
                        row.getProcessedAt(),
                        response.processedAt()
                ),
                () -> assertEquals(
                        row.getReservationOrderId(),
                        response.reservationOrderId()
                ),
                () -> assertEquals(
                        row.getFailureReason(),
                        response.failureReason()
                ),
                () -> assertEquals(
                        status,
                        row.getStatus()
                )
        );
        verify(waitlistMapper).countForUser(
                1L,
                query
        );
        verify(waitlistMapper).selectPageForUser(
                1L,
                query,
                0L
        );
        verifyNoMoreInteractions(waitlistMapper);
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper
        );
    }

    @Test
    void listWaitlists_shouldReadTimeAfterListQuery() {
        var query = new WaitlistQuery(
                WaitlistStatus.WAITING,
                1,
                10
        );
        var row = waitingListRow(
                NOW.plusSeconds(30),
                NOW.plusDays(1)
        );
        var currentInstant = new AtomicReference<>(CLOCK.instant());
        Clock queryClock = mock(Clock.class);
        when(queryClock.getZone()).thenReturn(ZoneOffset.UTC);
        when(queryClock.instant()).thenAnswer(invocation -> currentInstant.get());
        var timedService = new WaitlistServiceImpl(
                accountWriteGuard,
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper,
                queryClock
        );
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(1L);
        when(waitlistMapper.selectPageForUser(
                1L,
                query,
                0L
        )).thenAnswer(invocation -> {
            // 模拟数据库查询耗时跨过截止点，不需要让测试真的等待
            currentInstant.set(CLOCK.instant().plusSeconds(60));
            return List.of(row);
        });

        var response = timedService.listWaitlists(
                1L,
                query
        ).records().getFirst();

        assertEquals(
                "候补已截止",
                response.statusHint()
        );
        verify(queryClock).instant();
    }

    @Test
    void listWaitlists_shouldUseOneTimeForEntirePage() {
        var query = new WaitlistQuery(
                WaitlistStatus.WAITING,
                1,
                10
        );
        var first = waitingListRow(
                NOW.plusSeconds(30),
                NOW.plusDays(1)
        );
        var second = waitingListRow(
                NOW.plusSeconds(30),
                NOW.plusDays(1)
        );
        second.setId(501L);
        Clock queryClock = mock(Clock.class);
        when(queryClock.getZone()).thenReturn(ZoneOffset.UTC);
        // 如果错误地逐条读取时间，第二条记录就会得到不同的提示
        when(queryClock.instant()).thenReturn(
                CLOCK.instant(),
                CLOCK.instant().plusSeconds(60)
        );
        var timedService = new WaitlistServiceImpl(
                accountWriteGuard,
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper,
                queryClock
        );
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(2L);
        when(waitlistMapper.selectPageForUser(
                1L,
                query,
                0L
        )).thenReturn(List.of(
                first,
                second
        ));

        var response = timedService.listWaitlists(
                1L,
                query
        );

        assertEquals(
                2,
                response.records().size()
        );
        assertTrue(response.records().stream().allMatch(record -> record.statusHint() == null));
        verify(queryClock).instant();
    }

    private WaitlistListRow waitingListRow(
            LocalDateTime bookingEndTime,
            LocalDateTime startTime
    ) {
        var row = new WaitlistListRow();
        row.setId(500L);
        row.setSessionId(100L);
        row.setStatus(WaitlistStatus.WAITING);
        row.setJoinedAt(NOW.minusHours(1));
        row.setBookingEndTime(bookingEndTime);
        row.setStartTime(startTime);
        return row;
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5})
    void listWaitlists_shouldReturnEmptyPage_whenOffsetExceedsTotal(long total) {
        var query = new WaitlistQuery(
                null,
                2,
                10
        );
        when(waitlistMapper.countForUser(
                1L,
                query
        )).thenReturn(total);
        var response = service.listWaitlists(
                1L,
                query
        );
        assertEquals(
                total,
                response.total()
        );
        assertEquals(
                List.of(),
                response.records()
        );
        verify(
                waitlistMapper,
                never()
        ).selectPageForUser(
                1L,
                query,
                10L
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void listWaitlists_shouldRequireIdentity(Long userId) {
        assertError(
                ErrorCode.UNAUTHORIZED,
                () -> service.listWaitlists(
                        userId,
                        new WaitlistQuery(
                                null,
                                1,
                                10
                        )
                )
        );
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void listWaitlists_shouldRejectInvalidPagination() {
        assertError(
                ErrorCode.BAD_REQUEST,
                () -> service.listWaitlists(
                        1L,
                        null
                )
        );
        for (var query : List.of(
                new WaitlistQuery(
                        null,
                        0,
                        10
                ),
                new WaitlistQuery(
                        null,
                        1,
                        0
                ),
                new WaitlistQuery(
                        null,
                        1,
                        101
                )
        )) {
            assertError(
                    ErrorCode.BAD_REQUEST,
                    () -> service.listWaitlists(
                            1L,
                            query
                    )
            );
        }
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void waitlistQuery_shouldApplyDefaultsAndCalculateLargeOffset() {
        var query = new WaitlistQuery(
                null,
                null,
                null
        );
        assertEquals(
                1,
                query.pageNum()
        );
        assertEquals(
                10,
                query.pageSize()
        );
        assertEquals(
                214748364600L,
                new WaitlistQuery(
                        null,
                        Integer.MAX_VALUE,
                        100
                ).offset()
        );
    }

    @Test
    void cancel_shouldUpdateWaitingWithoutRestoringCapacity() {
        var parent = new Activity();
        parent.setId(10L);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(parent);
        var entry = waitingEntry();
        when(waitlistMapper.selectOwnedById(
                1L,
                500L
        )).thenReturn(entry);
        when(waitlistMapper.selectOwnedByIdForUpdate(
                1L,
                500L,
                100L
        )).thenReturn(entry);
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session(0));
        when(waitlistMapper.cancelWaiting(
                1L,
                500L,
                100L,
                NOW
        )).thenReturn(1);

        var response = service.cancel(
                1L,
                500L,
                "0"
        );

        assertEquals(
                500L,
                response.id()
        );
        assertEquals(
                WaitlistStatus.CANCELLED,
                response.status()
        );
        assertEquals(
                NOW.minusHours(1),
                response.joinedAt()
        );
        assertEquals(
                NOW,
                response.processedAt()
        );
        assertEquals(
                NOW,
                entry.getUpdatedAt()
        );
        assertNull(response.reservationOrderId());
        var order = inOrder(
                waitlistMapper,
                sessionMapper
        );
        order.verify(waitlistMapper).selectOwnedById(
                1L,
                500L
        );
        order.verify(sessionMapper).selectBySessionIdForUpdate(100L);
        order.verify(waitlistMapper).cancelWaiting(
                1L,
                500L,
                100L,
                NOW
        );
        verify(
                sessionMapper,
                never()
        ).incrementRemainingCapacity(
                any(),
                any()
        );
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                any(),
                any()
        );
        verifyNoInteractions(orderMapper);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void cancel_shouldRequireIdentity(Long userId) {
        assertError(
                ErrorCode.UNAUTHORIZED,
                () -> service.cancel(
                        userId,
                        500L,
                        "0"
                )
        );
        verifyNoInteractions(
                waitlistMapper,
                sessionMapper
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void cancel_shouldRejectInvalidEntryId(Long entryId) {
        assertError(
                ErrorCode.BAD_REQUEST,
                () -> service.cancel(
                        1L,
                        entryId,
                        "0"
                )
        );
        verifyNoInteractions(
                waitlistMapper,
                sessionMapper
        );
    }

    @Test
    void cancel_shouldRejectMissingOrForeignRecord() {
        assertError(
                ErrorCode.NOT_FOUND,
                () -> service.cancel(
                        1L,
                        500L,
                        "0"
                )
        );
        verify(waitlistMapper).selectOwnedById(
                1L,
                500L
        );
        verifyNoInteractions(sessionMapper);
    }

    @Test
    void cancel_shouldRejectMissingSession() {
        when(waitlistMapper.selectOwnedById(
                1L,
                500L
        )).thenReturn(waitingEntry());
        assertError(
                ErrorCode.NOT_FOUND,
                () -> service.cancel(
                        1L,
                        500L,
                        "0"
                )
        );
        verify(
                waitlistMapper,
                never()
        ).cancelWaiting(
                any(),
                any(),
                any(),
                any()
        );
    }

    @ParameterizedTest
    @EnumSource(value = WaitlistStatus.class, names = {"SUCCESS", "FAILED", "CANCELLED", "EXPIRED"})
    void cancel_shouldRejectTerminalStatus(WaitlistStatus status) {
        var parent = new Activity();
        parent.setId(10L);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(parent);
        var entry = waitingEntry();
        entry.setStatus(status);
        when(waitlistMapper.selectOwnedById(
                1L,
                500L
        )).thenReturn(entry);
        when(waitlistMapper.selectOwnedByIdForUpdate(
                1L,
                500L,
                100L
        )).thenReturn(entry);
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session(0));
        assertError(
                ErrorCode.CONFLICT,
                () -> service.cancel(
                        1L,
                        500L,
                        "0"
                )
        );
        verify(
                waitlistMapper,
                never()
        ).cancelWaiting(
                any(),
                any(),
                any(),
                any()
        );
    }

    @Test
    void cancel_shouldRejectConcurrentStateChange() {
        var parent = new Activity();
        parent.setId(10L);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(parent);
        var entry = waitingEntry();
        when(waitlistMapper.selectOwnedById(
                1L,
                500L
        )).thenReturn(entry);
        when(waitlistMapper.selectOwnedByIdForUpdate(
                1L,
                500L,
                100L
        )).thenReturn(entry);
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session(0));
        assertError(
                ErrorCode.CONFLICT,
                () -> service.cancel(
                        1L,
                        500L,
                        "0"
                )
        );
        assertEquals(
                WaitlistStatus.WAITING,
                entry.getStatus()
        );
        assertNull(entry.getProcessedAt());
        verifyNoInteractions(orderMapper);
    }

    @Test
    void cancel_shouldAllowGivingUpWaiting_evenAfterDeadline() {
        var parent = new Activity();
        parent.setId(10L);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(parent);
        var session = session(0);
        session.setBookingEndTime(NOW.minusMinutes(1));
        when(waitlistMapper.selectOwnedById(
                1L,
                500L
        )).thenReturn(waitingEntry());
        when(waitlistMapper.selectOwnedByIdForUpdate(
                1L,
                500L,
                100L
        )).thenReturn(waitingEntry());
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        when(waitlistMapper.cancelWaiting(
                1L,
                500L,
                100L,
                NOW
        )).thenReturn(1);
        assertEquals(
                WaitlistStatus.CANCELLED,
                service.cancel(
                        1L,
                        500L,
                        "0"
                ).status()
        );
    }

    private WaitlistEntry waitingEntry() {
        var entry = new WaitlistEntry();
        entry.setId(500L);
        entry.setUserId(1L);
        entry.setSessionId(100L);
        entry.setStatus(WaitlistStatus.WAITING);
        entry.setJoinedAt(NOW.minusHours(1));
        return entry;
    }

    @Test
    void apply_shouldSaveWaitingWithoutDeductingCapacity_whenSoldOut() {
        stubEligible(session(0));
        when(waitlistMapper.insert(any(WaitlistEntry.class))).thenAnswer(invocation -> {
            WaitlistEntry entry = invocation.getArgument(0);
            entry.setId(500L);
            return 1;
        });
        var response = service.apply(
                1L,
                REQUEST,
                "0"
        );
        var captor = ArgumentCaptor.forClass(WaitlistEntry.class);
        verify(waitlistMapper).insert(captor.capture());
        var saved = captor.getValue();
        assertAll(
                () -> assertEquals(
                        500L,
                        response.id()
                ),
                () -> assertEquals(
                        100L,
                        response.sessionId()
                ),
                () -> assertEquals(
                        WaitlistStatus.WAITING,
                        response.status()
                ),
                () -> assertEquals(
                        NOW,
                        response.joinedAt()
                ),
                () -> assertEquals(
                        1L,
                        saved.getUserId()
                ),
                () -> assertEquals(
                        NOW,
                        saved.getCreatedAt()
                ),
                () -> assertEquals(
                        NOW,
                        saved.getUpdatedAt()
                ),
                () -> assertNull(saved.getProcessedAt()),
                () -> assertNull(saved.getReservationOrderId()),
                () -> assertNull(saved.getFailureReason()),
                () -> assertNull(response.reservationOrderId()),
                () -> assertNull(response.processedAt())
        );
        var order = inOrder(
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper
        );
        order.verify(activityMapper).selectByIdForShare(10L);
        order.verify(sessionMapper).selectBySessionIdForUpdate(100L);
        order.verify(orderMapper).countConfirmedByUserIdAndSessionId(
                1L,
                100L
        );
        order.verify(waitlistMapper).countWaitingByUserIdAndSessionId(
                1L,
                100L
        );
        order.verify(waitlistMapper).insert(saved);
        verify(
                sessionMapper,
                never()
        ).decrementRemainingCapacity(
                any(),
                any()
        );
        verify(
                orderMapper,
                never()
        ).insert(any(ReservationOrder.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void apply_shouldRejectInvalidIdentity(Long userId) {
        assertError(
                ErrorCode.UNAUTHORIZED,
                () -> service.apply(
                        userId,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void apply_shouldRejectInvalidSessionId(Long sessionId) {
        assertError(
                ErrorCode.BAD_REQUEST,
                () -> service.apply(
                        1L,
                        new CreateWaitlistRequest(sessionId),
                        "0"
                )
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldRejectNullRequest() {
        assertError(
                ErrorCode.BAD_REQUEST,
                () -> service.apply(
                        1L,
                        null,
                        "0"
                )
        );
        verifyNoInteractions(
                sessionMapper,
                activityMapper,
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldRejectMissingSession() {
        assertError(
                ErrorCode.NOT_FOUND,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                activityMapper,
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldRejectMissingActivity() {
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        assertError(
                ErrorCode.NOT_FOUND,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivityStatus.class, names = {"DRAFT", "CANCELLED"})
    void apply_shouldRejectNonPublishedActivity(ActivityStatus status) {
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session(0));
        Activity activity = new Activity();
        activity.setId(10L);
        activity.setStatus(status);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @ParameterizedTest
    @EnumSource(value = ActivitySessionStatus.class, names = {"CANCELLING", "CANCELLED"})
    void apply_shouldRejectNonScheduledSession(ActivitySessionStatus status) {
        ActivitySession session = session(0);
        session.setStatus(status);
        stubEligible(session);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldRejectStartedSession() {
        ActivitySession session = session(0);
        session.setStartTime(NOW);
        stubEligible(session);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldRejectBeforeOpening() {
        ActivitySession session = session(0);
        session.setBookingStartTime(NOW.plusMinutes(1));
        stubEligible(session);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void apply_shouldRejectAtOrAfterDeadline(int minutes) {
        ActivitySession session = session(0);
        session.setBookingEndTime(NOW.plusMinutes(minutes));
        stubEligible(session);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(
                orderMapper,
                waitlistMapper
        );
    }

    @Test
    void apply_shouldAllowAtOpening() {
        ActivitySession session = session(0);
        session.setBookingStartTime(NOW);
        stubEligible(session);
        when(waitlistMapper.insert(any(WaitlistEntry.class))).thenReturn(1);
        assertEquals(
                WaitlistStatus.WAITING,
                service.apply(
                        1L,
                        REQUEST,
                        "0"
                ).status()
        );
    }

    @Test
    void apply_shouldRejectUserWithConfirmedOrder() {
        stubEligible(session(0));
        when(orderMapper.countConfirmedByUserIdAndSessionId(
                1L,
                100L
        )).thenReturn(1L);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verifyNoInteractions(waitlistMapper);
    }

    @Test
    void apply_shouldRejectDuplicateWaiting() {
        stubEligible(session(0));
        when(waitlistMapper.countWaitingByUserIdAndSessionId(
                1L,
                100L
        )).thenReturn(1L);
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verify(
                waitlistMapper,
                never()
        ).insert(any(WaitlistEntry.class));
    }

    @Test
    void apply_shouldRecommendReservation_whenCapacityAvailableAndQueueEmpty() {
        stubEligible(session(1));
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
        verify(
                waitlistMapper,
                never()
        ).insert(any(WaitlistEntry.class));
    }

    @Test
    void apply_shouldJoinQueue_whenCapacityReleasedButQueueExists() {
        stubEligible(session(1));
        when(waitlistMapper.countWaitingBySessionId(100L)).thenReturn(2L);
        when(waitlistMapper.insert(any(WaitlistEntry.class))).thenReturn(1);
        assertEquals(
                WaitlistStatus.WAITING,
                service.apply(
                        1L,
                        REQUEST,
                        "0"
                ).status()
        );
    }

    @Test
    void apply_shouldTranslateUniqueConflict() {
        stubEligible(session(0));
        when(waitlistMapper.insert(any(WaitlistEntry.class)))
                .thenThrow(new DuplicateKeyException("duplicate WAITING"));
        assertError(
                ErrorCode.CONFLICT,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
    }

    @Test
    void apply_shouldFail_whenInsertDoesNotSaveRecord() {
        stubEligible(session(0));
        assertError(
                ErrorCode.INTERNAL_SERVER_ERROR,
                () -> service.apply(
                        1L,
                        REQUEST,
                        "0"
                )
        );
    }

    private void assertError(
            ErrorCode code,
            Runnable action
    ) {
        assertEquals(
                code,
                assertThrows(
                        BusinessException.class,
                        action::run
                ).getErrorCode()
        );
    }

    private void stubEligible(ActivitySession session) {
        when(sessionMapper.selectActivityIdBySessionId(100L)).thenReturn(10L);
        when(sessionMapper.selectBySessionIdForUpdate(100L)).thenReturn(session);
        Activity activity = new Activity();
        activity.setId(10L);
        activity.setStatus(ActivityStatus.PUBLISHED);
        when(activityMapper.selectByIdForShare(10L)).thenReturn(activity);
    }

    private ActivitySession session(int remaining) {
        ActivitySession session = new ActivitySession();
        session.setId(100L);
        session.setActivityId(10L);
        session.setStatus(ActivitySessionStatus.SCHEDULED);
        session.setRemainingCapacity(remaining);
        session.setStartTime(NOW.plusDays(2));
        session.setBookingStartTime(NOW.minusDays(1));
        session.setBookingEndTime(NOW.plusDays(1));
        return session;
    }
}
