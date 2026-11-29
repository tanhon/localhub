package com.localhub.hotreservation.controller;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotSessionPhase;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.messaging.HotStreamDiagnostics;
import com.localhub.hotreservation.service.*;
import com.localhub.hotreservation.service.impl.HotSessionDiagnosticsServiceImpl;

import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

/** 验证 JWT 身份、管理员边界及 202/503 的受理语义。 */
@WebMvcTest({HotReservationController.class, AdminHotSessionController.class})
@Import(HotSessionDiagnosticsServiceImpl.class)
class HotReservationControllerTest extends JwtMvcTestSupport {
    @MockitoBean HotReservationService service;
    @MockitoBean HotSessionLifecycleService lifecycle;
    @MockitoBean HotAdmissionCache admissionCache;
    @MockitoBean HotPublishQueueCache publishQueue;
    @MockitoBean HotCommandLog log;
    @MockitoBean HotReservationMapper mapper;
    static final String BODY =
            "{\"requestId\":\"12345678-1234-1234-1234-123456789abc\",\"type\":\"RESERVE\"}";

    @Test
    void confirmedLog_shouldReturn202UsingJwtIdentity() throws Exception {
        when(service.submit(eq(5371L), eq(1L), eq(0L), any()))
                .thenReturn(new HotCommandResponse("request", "ACCEPTED", null, null));
        mockMvc.perform(
                        authenticatedPost("/api/hot-sessions/5371/commands")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("ACCEPTED"));
    }

    @Test
    void missingConfirm_shouldReturn503WithRequestId() throws Exception {
        when(service.submit(eq(5371L), eq(1L), eq(0L), any()))
                .thenReturn(new HotCommandResponse("request", "UNKNOWN", null, "待确认"));
        mockMvc.perform(
                        authenticatedPost("/api/hot-sessions/5371/commands")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.data.requestId").value("request"));
    }

    @Test
    void anonymousRequest_shouldBeRejected() throws Exception {
        mockMvc.perform(
                        post("/api/hot-sessions/5371/commands")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void ordinaryUser_shouldNotPauseAdmissions() throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/hot-sessions/5371/pause"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(lifecycle);
    }

    @Test
    void publishBacklog_shouldExposeDrainProgressOnlyToAdmin() throws Exception {
        String path = "/api/admin/hot-sessions/5371/publish-backlog";
        String requestId = "12345678-1234-1234-1234-123456789abc";
        mockMvc.perform(authenticatedGet(path).param("requestId", requestId)).andExpect(status().isForbidden());
        verifyNoInteractions(lifecycle);

        verifyNoInteractions(mapper, admissionCache, publishQueue, log);
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.DRAINING, 2, 1, -1, null, 0));
        when(publishQueue.pendingPublishStats(5371, 2))
                .thenReturn(new HotPublishQueueCache.PublishQueueStats(3, 1200L, requestId, 1L, 0L));
        when(log.diagnostics(5371)).thenReturn(new HotStreamDiagnostics(
                "localhub.hot.5371", "NOT_CONNECTED", null, null, null, false, null, null, null, null));
        when(mapper.selectSyncQueueStatus(5371)).thenReturn(new HotReservationMapper.SyncQueueStatus(0, null, null));
        when(admissionCache.command(5371, requestId)).thenReturn(
                new HotCommand(5371, requestId, 1, 0L, HotCommand.Kind.RESERVE, null, 2, 1, 5001));
        mockMvc.perform(get(path).param("requestId", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(1, List.of("ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("DRAINING"))
                .andExpect(jsonPath("$.data.pendingCount").value(3))
                .andExpect(jsonPath("$.data.oldestPendingAgeMs").value(1200))
                .andExpect(jsonPath("$.data.oldestPendingRequestId").value(requestId))
                .andExpect(jsonPath("$.data.request.stage").value("PUBLISH_UNCONFIRMED"));
    }

    @Test
    void queryRequiresLowercaseUuid() throws Exception {
        mockMvc.perform(authenticatedGet("/api/hot-sessions/5371/commands/12345678-1234-1234-1234-123456789ABC"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void stateReturns404UntilControlRowExists() throws Exception {
        String bearer = "Bearer " + signedTokenForTest(1, List.of("ADMIN"));
        String path = "/api/admin/hot-sessions/5371";
        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("热点运行状态不存在"));
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, HotSessionPhase.READY, 1, 1, -1, null, 0));
        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("READY"));
    }

    @Test
    void listAddAndRemoveExposeTheOriginalAdminRoutes() throws Exception {
        String bearer = adminBearer();
        String path = "/api/admin/hot-sessions";
        when(lifecycle.hotspotSessionIds()).thenReturn(List.of(5371L));
        when(lifecycle.addHotspot(5371)).thenReturn(state(HotSessionPhase.PENDING));
        when(lifecycle.removeHotspot(5371)).thenReturn(state(HotSessionPhase.REMOVAL_DRAINING));

        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0]").value(5371));
        mockMvc.perform(put(path + "/5371").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("PENDING"));
        mockMvc.perform(delete(path + "/5371").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("REMOVAL_DRAINING"));
    }

    @Test
    void pauseAndResumeReadTheStateAfterEachOperation() throws Exception {
        String bearer = adminBearer();
        String path = "/api/admin/hot-sessions/5371";
        when(mapper.selectState(5371)).thenReturn(state(HotSessionPhase.DRAINING), state(HotSessionPhase.READY));

        mockMvc.perform(post(path + "/pause").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("DRAINING"));
        mockMvc.perform(post(path + "/resume").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("READY"));

        var ordered = inOrder(lifecycle, mapper);
        ordered.verify(lifecycle).pause(5371);
        ordered.verify(mapper).selectState(5371);
        ordered.verify(lifecycle).resume(5371);
        ordered.verify(mapper).selectState(5371);
    }

    @Test
    void backlogAcceptsAnOmittedRequestIdAndRejectsAnInvalidOne() throws Exception {
        String path = "/api/admin/hot-sessions/5371/publish-backlog";
        String bearer = adminBearer();
        mockMvc.perform(get(path).param("requestId", "invalid").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(mapper);

        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isNotFound());
        verify(mapper).selectState(5371);
        verifyNoInteractions(admissionCache, publishQueue, log);
    }

    @Test
    void queryReturnsTheUsersAlreadyCommittedResult() throws Exception {
        String requestId = "12345678-1234-1234-1234-123456789abc";
        when(service.query(5371, 1, requestId))
                .thenReturn(new HotCommandResponse(requestId, "SUCCEEDED", 44L, null));
        mockMvc.perform(authenticatedGet("/api/hot-sessions/5371/commands/" + requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.businessId").value(44));
    }

    private String adminBearer() {
        return "Bearer " + signedTokenForTest(1, List.of("ADMIN"));
    }

    private static HotState state(HotSessionPhase phase) {
        return new HotState(5371, phase, 1, 1, -1, null, 0);
    }
}
