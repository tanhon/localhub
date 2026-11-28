package com.localhub.waitlist.controller;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.response.PageResponse;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实 JWT 过滤链验证死信查询权限和响应字段 */
@WebMvcTest(AdminWaitlistFailureController.class)
class AdminWaitlistFailureControllerTest extends JwtMvcTestSupport {

    private static final String PATH = "/api/admin/waitlist-failures";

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
                LocalDateTime.of(2026, 11, 9, 9, 0));
        when(failures.listArchived(query)).thenReturn(PageResponse.of(1, 1, 10, List.of(failure)));

        mockMvc.perform(authenticatedGet(PATH).param("eventId", eventId.toString()).param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].eventId").value(eventId.toString()))
                .andExpect(jsonPath("$.data.records[0].failureCode").value("SESSION_MISMATCH"))
                .andExpect(jsonPath("$.data.records[0].brokerReason").value("rejected"))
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
}
