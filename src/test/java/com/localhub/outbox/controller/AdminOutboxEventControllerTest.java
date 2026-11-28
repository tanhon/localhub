package com.localhub.outbox.controller;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.AdminOutboxEventDetailResponse;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxEventResponse;
import com.localhub.outbox.service.OutboxEventService;
import com.localhub.outbox.service.OutboxEventRetryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实JWT过滤链验证新管理端路径，只替换业务Service，不连接数据库 */
@WebMvcTest(AdminOutboxEventController.class)
class AdminOutboxEventControllerTest extends JwtMvcTestSupport {
    private static final String PATH = "/api/admin/outbox-events";
    @MockitoBean private OutboxEventService service;
    @MockitoBean private OutboxEventRetryService retryService;

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }

    @Test
    void adminQuery_shouldDefaultToDeadAndIgnoreUnexposedFields() throws Exception {
        var query = new AdminOutboxEventQuery(null, null, null);
        when(service.listEventsForAdmin(query)).thenReturn(PageResponse.of(0, 1, 20, List.of()));

        mockMvc.perform(authenticatedGet(PATH).param("userId", "999")
                        .param("payload", "ignored").param("retryCount", "0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.totalPages").value(0))
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(20))
                .andExpect(jsonPath("$.data.records").isEmpty())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));
        verify(service).listEventsForAdmin(query);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest
    @EnumSource(OutboxEventStatus.class)
    void adminQuery_shouldBindEachStatusAndReturnMetadataWithoutPayload(OutboxEventStatus state) throws Exception {
        var now = LocalDateTime.of(2026, 11, 1, 8, 0);
        var query = new AdminOutboxEventQuery(state, 2, 1);
        var event = new AdminOutboxEventResponse("event-for-test", OutboxEventType.WAITLIST_SUCCESS,
                "WAITLIST_SUCCESS:300", state, 5, "IllegalStateException", now, now, now);
        when(service.listEventsForAdmin(query)).thenReturn(PageResponse.of(2, 2, 1, List.of(event)));

        mockMvc.perform(authenticatedGet(PATH).param("pageSize", "1")
                        .param("status", state.name()).param("pageNum", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value("event-for-test"))
                .andExpect(jsonPath("$.data.records[0].eventType").value("WAITLIST_SUCCESS"))
                .andExpect(jsonPath("$.data.records[0].dedupKey").value("WAITLIST_SUCCESS:300"))
                .andExpect(jsonPath("$.data.records[0].status").value(state.name()))
                .andExpect(jsonPath("$.data.records[0].retryCount").value(5))
                .andExpect(jsonPath("$.data.records[0].lastError").value("IllegalStateException"))
                .andExpect(jsonPath("$.data.records[0].nextRetryAt").value("2026-11-01T08:00:00"))
                .andExpect(jsonPath("$.data.records[0].createdAt").value("2026-11-01T08:00:00"))
                .andExpect(jsonPath("$.data.records[0].updatedAt").value("2026-11-01T08:00:00"))
                .andExpect(jsonPath("$.data.records[0].payload").doesNotExist())
                .andExpect(jsonPath("$.data.records[0].processedAt").doesNotExist());
        verify(service).listEventsForAdmin(query);
        verifyNoMoreInteractions(service);
    }

    @Test
    void adminDetail_shouldQueryExactIdAndReturnBothStatesWithoutPayload() throws Exception {
        var eventId = UUID.randomUUID();
        var now = LocalDateTime.of(2026, 11, 1, 8, 0);
        when(service.getEventForAdmin(eventId)).thenReturn(new AdminOutboxEventDetailResponse(
                eventId.toString(), OutboxEventType.WAITLIST_CAPACITY_AVAILABLE,
                "WAITLIST_CAPACITY_AVAILABLE:300", 12L,
                OutboxEventStatus.PENDING, 0, null, now, null,
                OutboxPublishStatus.CONFIRMED, 2L, null, null, now, now
        ));

        mockMvc.perform(authenticatedGet(PATH + "/" + eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(eventId.toString()))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.publishStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.publishAttemptCount").value(2))
                .andExpect(jsonPath("$.data.sessionId").value(12))
                .andExpect(jsonPath("$.data.payload").doesNotExist())
                .andExpect(jsonPath("$.data.publishAttemptId").doesNotExist());
        verify(service).getEventForAdmin(eventId);
    }

    @ParameterizedTest
    @CsvSource({"pageNum,0", "pageNum,-1", "pageNum,abc", "pageNum,2147483648",
            "pageSize,0", "pageSize,-1", "pageSize,101", "pageSize,abc", "status,UNKNOWN", "status,dead"})
    void invalidQuery_shouldReturn400BeforeService(String parameter, String value) throws Exception {
        mockMvc.perform(authenticatedGet(PATH).param(parameter, value))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(service);
    }

    @Test
    void maximumSizeAndLargePage_shouldBeAccepted() throws Exception {
        var query = new AdminOutboxEventQuery(null, Integer.MAX_VALUE, 100);
        when(service.listEventsForAdmin(query)).thenReturn(PageResponse.of(0, query.pageNum(), 100, List.of()));
        mockMvc.perform(authenticatedGet(PATH).param("pageNum", String.valueOf(Integer.MAX_VALUE))
                        .param("pageSize", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pageSize").value(100));
        verify(service).listEventsForAdmin(query);
    }

    @Test
    void noToken_shouldReturn401EvenWithForgedAdminHeaders() throws Exception {
        mockMvc.perform(get(PATH).header("X-User-Id", "1").header("X-Role", "ADMIN"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        verifyNoInteractions(service);
    }

    @Test
    void ordinaryUser_shouldReturn403EvenWithAdminQueryAndHeader() throws Exception {
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + signedTokenForTest(1L, List.of("USER")))
                        .header("X-Role", "ADMIN").param("role", "ADMIN"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(service);
    }
}
