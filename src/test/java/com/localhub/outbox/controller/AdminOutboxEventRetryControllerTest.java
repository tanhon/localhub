package com.localhub.outbox.controller;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublishStatus;
import com.localhub.outbox.dto.AdminOutboxPublicationQuery;
import com.localhub.outbox.dto.AdminOutboxPublicationResponse;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.service.OutboxEventRetryService;
import com.localhub.outbox.service.OutboxEventService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证人工重试的新路由及可信身份，不打印完整JWT */
@WebMvcTest(AdminOutboxEventController.class)
class AdminOutboxEventRetryControllerTest extends JwtMvcTestSupport {
    private static final UUID EVENT = UUID.fromString("4f6472c1-e5a8-49b4-aef4-373a671a1847");
    private static final UUID REQUEST = UUID.fromString("3bb2d926-8660-42d9-a473-29a60763b4c1");
    private static final String PATH = "/api/admin/outbox-events/" + EVENT + "/retry";
    private static final String PUBLICATIONS = "/api/admin/outbox-events/publications";
    private static final String PUBLICATION_RETRY = PUBLICATIONS + "/" + EVENT + "/retry";
    @MockitoBean private OutboxEventService queryService;
    @MockitoBean private OutboxEventRetryService retryService;
    @Autowired private Clock clock;

    @Override protected long jwtUserId() { return 7L; }
    @Override protected List<String> jwtRoles() { return List.of("ADMIN"); }

    @Test
    void retry_shouldUseVerifiedAdminAndConfirmRegistrationOnly() throws Exception {
        mockMvc.perform(authenticatedPost(PATH).header("X-User-Id", "999").param("operatorId", "888")
                        .contentType(MediaType.APPLICATION_JSON).content(body("  已排查  ")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("重试请求已登记，请查询事件处理结果"))
                .andExpect(jsonPath("$.data").isEmpty()).andExpect(cookie().doesNotExist("JSESSIONID"));
        verify(retryService).retryDeadEvent(7L, EVENT, new RetryOutboxEventRequest(REQUEST, "已排查"));
        verifyNoMoreInteractions(retryService);
        verifyNoInteractions(queryService);
    }

    @Test
    void adminShouldSeeDeadPublicationsByDefaultAndRegisterResend() throws Exception {
        var query = new AdminOutboxPublicationQuery(OutboxPublishStatus.DEAD, 1, 20);
        var row = new AdminOutboxPublicationResponse(EVENT.toString(), OutboxEventType.WAITLIST_CAPACITY_AVAILABLE,
                OutboxPublishStatus.DEAD, 5L, "AmqpException", null, null);
        when(queryService.listPublicationsForAdmin(query)).thenReturn(PageResponse.of(1, 1, 20, List.of(row)));

        mockMvc.perform(get(PUBLICATIONS).header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + signedTokenForTest(7L, List.of("ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].publishStatus").value("DEAD"))
                .andExpect(jsonPath("$.data.records[0].publishAttemptCount").value(5))
                .andExpect(jsonPath("$.data.records[0].payload").doesNotExist());
        mockMvc.perform(authenticatedPost(PUBLICATION_RETRY).header("X-User-Id", "999")
                        .contentType(MediaType.APPLICATION_JSON).content(body("  已排查  ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("重发请求已登记，请查询发布结果"));
        verify(queryService).listPublicationsForAdmin(query);
        verify(retryService).retryDeadPublication(7L, EVENT, new RetryOutboxEventRequest(REQUEST, "已排查"));
        verifyNoMoreInteractions(queryService, retryService);
    }

    @Test
    void publicationEndpointsShouldRequireAdminAndValidateInputs() throws Exception {
        String userToken = "Bearer " + signedTokenForTest(7L, List.of("USER"));
        String adminToken = "Bearer " + signedTokenForTest(7L, List.of("ADMIN"));
        mockMvc.perform(get(PUBLICATIONS)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(PUBLICATIONS).header(HttpHeaders.AUTHORIZATION, userToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post(PUBLICATION_RETRY).header(HttpHeaders.AUTHORIZATION, userToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body("已排查")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(PUBLICATIONS).header(HttpHeaders.AUTHORIZATION, adminToken)
                        .param("publishStatus", "invalid"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(authenticatedPost(PUBLICATION_RETRY)
                        .contentType(MediaType.APPLICATION_JSON).content(body("  ")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(queryService, retryService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-id", "invalid-id", "missing-reason", "blank-reason",
            "long-reason", "malformed-json", "empty-body", "invalid-event-id"})
    void invalidRequest_shouldReturn400WithoutService(String scenario) throws Exception {
        String json = switch (scenario) {
            case "missing-id" -> "{\"reason\":\"已排查\"}";
            case "invalid-id" -> "{\"requestId\":\"not-uuid\",\"reason\":\"已排查\"}";
            case "missing-reason" -> "{\"requestId\":\"" + REQUEST + "\"}";
            case "blank-reason" -> body("   ");
            case "long-reason" -> body("x".repeat(201));
            case "malformed-json" -> "{";
            case "empty-body" -> "";
            default -> body("已排查");
        };
        String path = scenario.equals("invalid-event-id") ? "/api/admin/outbox-events/not-uuid/retry" : PATH;
        mockMvc.perform(authenticatedPost(path).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(retryService, queryService);
    }

    @Test
    void maximumReasonLength_shouldBeAccepted() throws Exception {
        mockMvc.perform(authenticatedPost(PATH).contentType(MediaType.APPLICATION_JSON).content(body("x".repeat(200))))
                .andExpect(status().isOk());
        verify(retryService).retryDeadEvent(7L, EVENT, new RetryOutboxEventRequest(REQUEST, "x".repeat(200)));
    }

    @Test
    void missingAuthentication_shouldReturn401() throws Exception {
        mockMvc.perform(post(PATH).header("X-Role", "ADMIN").contentType(MediaType.APPLICATION_JSON).content(body("已排查")))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(retryService, queryService);
    }

    @Test
    void ordinaryUser_shouldReturn403() throws Exception {
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + signedTokenForTest(7L, List.of("USER")))
                        .header("X-Role", "ADMIN").contentType(MediaType.APPLICATION_JSON).content(body("已排查")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(retryService, queryService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0", "-1", "abc", "9223372036854775808"})
    void missingOrInvalidSubject_shouldBeRejectedBeforeController(String subject) throws Exception {
        var now = clock.instant();
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").id(UUID.randomUUID().toString())
                .audience(List.of("localhub-api")).issuedAt(now).expiresAt(now.plusSeconds(900))
                .claim("roles", List.of("ADMIN"));
        if (subject != null) claims.claim("sub", subject);
        String token = jwtEncoder.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();

        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body("已排查")))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(retryService, queryService);
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"NOT_FOUND", "CONFLICT", "INTERNAL_SERVER_ERROR"})
    void businessFailure_shouldKeepActualHttpStatus(ErrorCode code) throws Exception {
        doThrow(new BusinessException(code)).when(retryService).retryDeadEvent(anyLong(), any(), any());
        mockMvc.perform(authenticatedPost(PATH).contentType(MediaType.APPLICATION_JSON).content(body("已排查")))
                .andExpect(status().is(code.getCode())).andExpect(jsonPath("$.code").value(code.getCode()));
    }

    private static String body(String reason) {
        return "{\"requestId\":\"" + REQUEST + "\",\"reason\":\"" + reason + "\"}";
    }
}
