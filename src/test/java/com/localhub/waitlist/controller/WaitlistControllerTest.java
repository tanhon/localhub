package com.localhub.waitlist.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.dto.WaitlistListItemResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.waitlist.service.WaitlistService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(WaitlistController.class)
class WaitlistControllerTest extends JwtMvcTestSupport {
    @MockitoBean private WaitlistService waitlistService;

    @Test
    void listWaitlists_shouldUseDefaultsAndIgnoreQueryIdentity() throws Exception {
        var query = new WaitlistQuery(null, 1, 10);
        when(waitlistService.listWaitlists(1L, query)).thenReturn(PageResponse.of(0, 1, 10, List.of()));
        mockMvc.perform(authenticatedGet("/api/waitlists").header("X-User-Id", "888").param("userId", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(10))
                .andExpect(jsonPath("$.data.records").isArray())
                .andExpect(jsonPath("$.data.records").isEmpty());
        verify(waitlistService).listWaitlists(1L, query);
    }

    @Test
    void listWaitlists_shouldBindStatusAndReturnDisplayFields() throws Exception {
        var now = LocalDateTime.of(2026, 10, 14, 10, 0);
        var query = new WaitlistQuery(WaitlistStatus.SUCCESS, 2, 1);
        var row = new WaitlistListItemResponse(500L, 100L, 10L, "城市音乐会", "文化中心",
                now.plusDays(1), now.plusDays(1).plusHours(2), WaitlistStatus.SUCCESS,
                now.minusDays(1), now, 600L, null, null);
        when(waitlistService.listWaitlists(1L, query)).thenReturn(PageResponse.of(2, 2, 1, List.of(row)));
        mockMvc.perform(authenticatedGet("/api/waitlists").header("X-User-Id", "1")
                        .param("status", "SUCCESS").param("pageNum", "2").param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.records[0].activityTitle").value("城市音乐会"))
                .andExpect(jsonPath("$.data.records[0].venueName").value("文化中心"))
                .andExpect(jsonPath("$.data.records[0].status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.records[0].statusHint").isEmpty())
                .andExpect(jsonPath("$.data.records[0].reservationOrderId").value(600));
        verify(waitlistService).listWaitlists(1L, query);
    }

    @Test
    void listWaitlists_shouldReturnClosedHintSeparatelyFromPersistedStatus() throws Exception {
        var now = LocalDateTime.of(2026, 10, 23, 10, 0);
        var query = new WaitlistQuery(WaitlistStatus.WAITING, 1, 10);
        var row = new WaitlistListItemResponse(500L, 100L, 10L, "城市音乐会", "文化中心",
                now.plusDays(1), now.plusDays(1).plusHours(2), WaitlistStatus.WAITING,
                now.minusDays(1), null, null, null, "候补已截止");
        when(waitlistService.listWaitlists(1L, query)).thenReturn(PageResponse.of(1, 1, 10, List.of(row)));

        mockMvc.perform(authenticatedGet("/api/waitlists").header("X-User-Id", "1").param("status", "WAITING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].status").value("WAITING"))
                .andExpect(jsonPath("$.data.records[0].statusHint").value("候补已截止"))
                .andExpect(jsonPath("$.data.records[0].processedAt").isEmpty())
                .andExpect(jsonPath("$.data.records[0].reservationOrderId").isEmpty());
        verify(waitlistService).listWaitlists(1L, query);
    }

    @ParameterizedTest
    @CsvSource({"pageNum,0", "pageNum,-1", "pageNum,abc", "pageSize,0",
            "pageSize,101", "status,UNKNOWN"})
    void listWaitlists_shouldRejectInvalidQuery(String parameter, String value) throws Exception {
        mockMvc.perform(authenticatedGet("/api/waitlists").header("X-User-Id", "1").param(parameter, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(waitlistService);
    }

    @Test
    void listWaitlists_shouldRequireIdentity() throws Exception {
        mockMvc.perform(get("/api/waitlists").header("X-User-Id", "1"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(waitlistService);
    }

    @Test
    void cancel_shouldReturnCancelledRecordWithoutBody() throws Exception {
        var now = LocalDateTime.of(2026, 10, 14, 10, 0);
        when(waitlistService.cancel(1L, 500L, "0")).thenReturn(
                new WaitlistResponse(500L, 100L, WaitlistStatus.CANCELLED, now.minusHours(1), null, now));
        mockMvc.perform(authenticatedPost("/api/waitlists/500/cancel").header("X-User-Id", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(500))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.joinedAt").value("2026-10-14T09:00:00"))
                .andExpect(jsonPath("$.data.processedAt").value("2026-10-14T10:00:00"));
        verify(waitlistService).cancel(1L, 500L, "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void cancel_shouldRejectInvalidEntryId(String id) throws Exception {
        mockMvc.perform(authenticatedPost("/api/waitlists/{id}/cancel", id).header("X-User-Id", "1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(waitlistService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void cancel_shouldIgnoreMalformedLegacyIdentity(String userId) throws Exception {
        mockMvc.perform(authenticatedPost("/api/waitlists/500/cancel").header("X-User-Id", userId))
                .andExpect(status().isOk());
        verify(waitlistService).cancel(1L, 500L, "0");
    }

    @ParameterizedTest
    @CsvSource({"NOT_FOUND,404,候补记录不存在", "CONFLICT,409,当前候补状态不允许取消",
            "CONFLICT,409,候补状态已变化，请刷新后重试"})
    void cancel_shouldReturnBusinessError(ErrorCode code, int status, String message) throws Exception {
        when(waitlistService.cancel(1L, 500L, "0")).thenThrow(new BusinessException(code, message));
        mockMvc.perform(authenticatedPost("/api/waitlists/500/cancel").header("X-User-Id", "1"))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(status))
                .andExpect(jsonPath("$.message").value(message));
    }

    @Test
    void cancel_shouldRequireIdentity() throws Exception {
        mockMvc.perform(post("/api/waitlists/500/cancel").header("X-User-Id", "1"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(waitlistService);
    }

    @Test
    void apply_shouldBindIdentityAndReturnWaiting() throws Exception {
        when(waitlistService.apply(1L, new CreateWaitlistRequest(100L), "0"))
                .thenReturn(new WaitlistResponse(500L, 100L, WaitlistStatus.WAITING,
                        LocalDateTime.of(2026, 10, 12, 10, 0), null, null));
        mockMvc.perform(authenticatedPost("/api/waitlists").header("X-User-Id", "999").param("userId", "888")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100,\"userId\":999}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(500))
                .andExpect(jsonPath("$.data.sessionId").value(100))
                .andExpect(jsonPath("$.data.status").value("WAITING"))
                .andExpect(jsonPath("$.data.joinedAt").value("2026-10-12T10:00:00"))
                .andExpect(jsonPath("$.data.reservationOrderId").isEmpty())
                .andExpect(jsonPath("$.data.processedAt").isEmpty());
        verify(waitlistService).apply(1L, new CreateWaitlistRequest(100L), "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"sessionId\":null}", "{\"sessionId\":0}",
            "{\"sessionId\":-1}", "{\"sessionId\":\"abc\"}", "{", ""})
    void apply_shouldRejectInvalidBody(String body) throws Exception {
        mockMvc.perform(authenticatedPost("/api/waitlists").header("X-User-Id", "1")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(waitlistService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void apply_shouldIgnoreMalformedLegacyHeader(String header) throws Exception {
        mockMvc.perform(authenticatedPost("/api/waitlists").header("X-User-Id", header)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100}"))
                .andExpect(status().isOk());
        verify(waitlistService).apply(1L, new CreateWaitlistRequest(100L), "0");
    }

    @Test
    void apply_shouldReturnUnauthorized_whenIdentityMissing() throws Exception {
        mockMvc.perform(post("/api/waitlists").header("X-User-Id", "1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":100}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("请先登录"));
        verifyNoInteractions(waitlistService);
    }

    @Test
    void apply_shouldReturnConflict_whenAlreadyWaiting() throws Exception {
        when(waitlistService.apply(1L, new CreateWaitlistRequest(100L), "0"))
                .thenThrow(new BusinessException(ErrorCode.CONFLICT, "你已经在该场次的候补队列中"));
        mockMvc.perform(authenticatedPost("/api/waitlists").header("X-User-Id", "1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("你已经在该场次的候补队列中"));
    }
}
