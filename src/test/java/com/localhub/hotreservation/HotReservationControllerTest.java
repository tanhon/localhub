package com.localhub.hotreservation;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.hotreservation.controller.HotReservationController;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.dto.HotPublishBacklog;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

/** 验证 JWT 身份、管理员边界及 202/503 的受理语义。 */
@WebMvcTest(HotReservationController.class)
class HotReservationControllerTest extends JwtMvcTestSupport {
    @MockitoBean HotReservationService service;
    @MockitoBean HotReservationLifecycle lifecycle;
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

        when(lifecycle.publishBacklog(5371, requestId)).thenReturn(new HotPublishBacklog(
                5371, 2, "DRAINING", 3L, 1200L, requestId, 1L, 0L, null, null,
                new HotPublishBacklog.RequestProgress(requestId, "PUBLISH_UNCONFIRMED", null, null, null, 1200L)));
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
        when(mapper.selectState(5371)).thenReturn(new HotState(5371, "READY", 1, 1, -1, null, 0));
        mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("READY"));
    }
}
