package com.localhub.waitlist.controller;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实 JWT 过滤链验证死信查询权限和响应字段 */
@WebMvcTest(AdminWaitlistFailureController.class)
class AdminWaitlistFailureControllerTest extends JwtMvcTestSupport {

    private static final String PATH = "/api/admin/waitlist-failures";
    private static final String RECOVER = PATH + "/{eventId}/recover";

    @MockitoBean
    private WaitlistAllocationFailureService failures;

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }

    @Test
    void adminShouldSeeApplicationAndBrokerReasons() throws Exception {
        UUID eventId = UUID.randomUUID();
        var query = new AdminWaitlistFailureQuery(eventId, 1, 10);
        var failure = new AdminWaitlistFailureResponse("key", eventId.toString(), "localhub.waitlist.allocate.1",
                "SESSION_MISMATCH", "InvalidWaitlistAllocationMessageException", "rejected",
                LocalDateTime.of(2026, 11, 9, 9, 0), "DONE", "CONFIRMED");
        when(failures.listArchived(query)).thenReturn(PageResponse.of(1, 1, 10, List.of(failure)));

        mockMvc.perform(authenticatedGet(PATH).param("eventId", eventId.toString()).param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].eventId").value(eventId.toString()))
                .andExpect(jsonPath("$.data.records[0].failureCode").value("SESSION_MISMATCH"))
                .andExpect(jsonPath("$.data.records[0].brokerReason").value("rejected"))
                .andExpect(jsonPath("$.data.records[0].eventStatus").value("DONE"))
                .andExpect(jsonPath("$.data.records[0].publishStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.records[0].payload").doesNotExist());
    }

    @Test
    void anonymousAndNormalUserShouldNotSeeDeadLetters() throws Exception {
        mockMvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + signedTokenForTest(1L, List.of("USER"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(failures);
    }

    @Test
    void invalidPageSizeShouldNotReachService() throws Exception {
        mockMvc.perform(authenticatedGet(PATH).param("pageSize", "101")).andExpect(status().isBadRequest());
        verifyNoInteractions(failures);
    }

    @Test
    void adminCanRecoverWithIdentityFromJwt() throws Exception {
        UUID event = UUID.randomUUID();
        UUID request = UUID.randomUUID();
        mockMvc.perform(authenticatedPost(RECOVER, event).contentType(MediaType.APPLICATION_JSON)
                        .content(recoveryBody(request, "已排查")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("消费死信恢复已完成，请查询事件和候补状态"));
        verify(failures).recoverDeadLetteredEvent(jwtUserId(), event, new RetryOutboxEventRequest(request, "已排查"));
    }

    @Test
    void recoveryRejectsAnonymousAndNormalUser() throws Exception {
        UUID event = UUID.randomUUID();
        String body = recoveryBody(UUID.randomUUID(), "已排查");
        mockMvc.perform(post(RECOVER, event).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(RECOVER, event).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(1L, List.of("USER"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(failures);
    }

    @Test
    void invalidRecoveryBodyDoesNotReachService() throws Exception {
        mockMvc.perform(authenticatedPost(RECOVER, UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
                        .content(recoveryBody(UUID.randomUUID(), " ")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(failures);
    }

    private static String recoveryBody(UUID request, String reason) {
        return "{\"requestId\":\"%s\",\"reason\":\"%s\"}".formatted(request, reason);
    }
}
