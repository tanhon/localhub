package com.localhub.activity.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.PublicActivityDetailCache;
import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activitychange.service.ActivityChangeService;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.activitysession.service.impl.ActivitySessionServiceImpl;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrganizerOwnershipIsolationTest {

    @Mock private ActivityMapper activityMapper;
    @Mock private ActivityCategoryMapper activityCategoryMapper;
    @Mock private VenueMapper venueMapper;
    @Mock private ActivitySessionMapper activitySessionMapper;
    @Mock private ReservationOrderMapper reservationOrderMapper;
    @Mock private WaitlistEntryMapper waitlistEntryMapper;
    @Mock private ActivityChangeService activityChangeService;
    @Mock private PublicActivityDetailCache publicActivityDetailCache;
    @Mock private PublicActivityDetailSnapshot publicActivityDetailSnapshot;

    private ActivityServiceImpl activityService;
    private ActivitySessionServiceImpl sessionService;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-06T08:00:00Z"), ZoneOffset.UTC);
        activityService = new ActivityServiceImpl(
                activityMapper, activityCategoryMapper, venueMapper, activitySessionMapper,
                reservationOrderMapper, waitlistEntryMapper, clock, activityChangeService,
                publicActivityDetailCache, publicActivityDetailSnapshot
        );
        sessionService = new ActivitySessionServiceImpl(
                activitySessionMapper, activityMapper, reservationOrderMapper,
                waitlistEntryMapper, clock, activityChangeService, publicActivityDetailSnapshot
        );
    }

    @Test
    void organizerCannotAccessOrMutateAnotherCreatorsActivity() {
        Activity foreign = activity(100L, 10L);
        when(activityMapper.selectById(100L)).thenReturn(foreign);
        when(activityMapper.selectByIdForUpdate(100L)).thenReturn(foreign);

        assertForbidden(() -> activityService.getActivityForOwner(100L, 25L));
        assertForbidden(() -> activityService.deleteDraftForOwner(100L, 25L));
        assertForbidden(() -> activityService.publishActivityForOwner(100L, 25L));
        assertForbidden(() -> activityService.cancelActivityForOwner(100L, 25L));
        assertForbidden(() -> activityService.updateActivityForOwner(
                100L, new UpdateActivityRequest(null, null, "改名", null, null, null), 25L
        ));
        verifyNoInteractions(activitySessionMapper);
    }

    @Test
    void organizerCanReadOwnActivity() {
        Activity owned = activity(100L, 25L);
        when(activityMapper.selectById(100L)).thenReturn(owned);

        var resp = activityService.getActivityForOwner(100L, 25L);
        assertEquals(100L, resp.id());
        assertEquals(25L, resp.creatorId());
    }

    @Test
    void organizerCannotAccessOrMutateSessionsOfForeignActivity() {
        Activity foreign = activity(100L, 10L);
        when(activityMapper.selectById(100L)).thenReturn(foreign);
        when(activityMapper.selectByIdForShare(100L)).thenReturn(foreign);

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 20, 14, 0);
        LocalDateTime t2 = LocalDateTime.of(2026, 12, 20, 16, 0);
        LocalDateTime b1 = LocalDateTime.of(2026, 12, 10, 9, 0);
        LocalDateTime b2 = LocalDateTime.of(2026, 12, 19, 18, 0);

        assertForbidden(() -> sessionService.listSessionsForOwner(100L, 25L));
        assertForbidden(() -> sessionService.createSessionForOwner(
                100L, new CreateActivitySessionRequest(t1, t2, b1, b2, "A厅", 30), 25L
        ));
        assertForbidden(() -> sessionService.deleteDraftSessionForOwner(100L, 200L, 25L));
        assertForbidden(() -> sessionService.cancelSessionForOwner(100L, 200L, 25L));
        assertForbidden(() -> sessionService.updateSessionForOwner(
                100L, 200L, new UpdateActivitySessionRequest(t1, t2, b1, b2, "A厅", 30), 25L
        ));
        verifyNoInteractions(activitySessionMapper);
    }

    @Test
    void organizerCanListOwnActivitySessions() {
        Activity owned = activity(100L, 25L);
        when(activityMapper.selectById(100L)).thenReturn(owned);
        when(activitySessionMapper.selectList(any())).thenReturn(List.of());

        assertEquals(List.of(), sessionService.listSessionsForOwner(100L, 25L));
    }

    private void assertForbidden(Runnable action) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
    }

    private Activity activity(Long id, Long creatorId) {
        Activity a = new Activity();
        a.setId(id);
        a.setCreatorId(creatorId);
        a.setCategoryId(1L);
        a.setVenueId(2L);
        a.setTitle("测试活动");
        a.setSummary("简介");
        a.setDescription("详情");
        a.setStatus(ActivityStatus.DRAFT);
        a.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        a.setUpdatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        return a;
    }
}
