package com.localhub.agentaction.controller;

import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.domain.AgentActionType;
import com.localhub.agentaction.dto.AgentActionCard;
import com.localhub.agentaction.dto.AgentActionError;
import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.dto.AgentActionResult;
import com.localhub.agentaction.dto.PrepareAgentActionRequest;
import com.localhub.agentaction.service.AgentActionService;
import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AgentActionController.class)
@DisplayName("Agent 操作账本接口")
class AgentActionControllerTest extends JwtMvcTestSupport {

    private static final String ROOT = "/api/agent-actions";
    private static final String ITEM = ROOT + "/{actionId}";
    private static final String CONFIRM = ITEM + "/confirm";
    private static final String REJECT = ITEM + "/reject";
    private static final String ACTION_ID = "589a6888-06fe-47a0-b554-c0761fd9d121";
    private static final Instant CREATED_AT = Instant.parse("2026-10-28T02:00:00Z");
    private static final Instant CONFIRMED_AT = CREATED_AT.plusSeconds(30);

    @MockitoBean
    private AgentActionService agentActionService;

    @Override
    protected long jwtUserId() {
        return 7L;
    }

    @Test
    void prepareUsesJwtIdentityAndSerializesTheCard() throws Exception {
        var request = new PrepareAgentActionRequest("prepare:one-1.0_x", AgentActionType.RESERVE, 100L, null);
        when(agentActionService.prepare(jwtUserId(), request)).thenReturn(snapshot(AgentActionStatus.PENDING));

        mockMvc.perform(authenticatedPost(ROOT)
                        .header("X-User-Id", "999")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"prepareRequestId":"prepare:one-1.0_x","actionType":"RESERVE","sessionId":100}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.actionType").value("RESERVE"))
                .andExpect(jsonPath("$.data.sessionId").value(100))
                .andExpect(jsonPath("$.data.targetId").value(nullValue()))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.createdAt").value("2026-10-28T02:00:00Z"))
                .andExpect(jsonPath("$.data.expiresAt").value("2026-10-28T02:05:00Z"))
                .andExpect(jsonPath("$.data.confirmedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.card.activityId").value(20))
                .andExpect(jsonPath("$.data.card.activityTitle").value("城市音乐会"))
                .andExpect(jsonPath("$.data.card.venueName").value("文化中心"))
                .andExpect(jsonPath("$.data.card.startsAt").value("2026-10-28T03:00:00Z"))
                .andExpect(jsonPath("$.data.card.endsAt").value("2026-10-28T04:00:00Z"))
                .andExpect(jsonPath("$.data.card.remainingCapacitySnapshot").value(1))
                .andExpect(jsonPath("$.data.card.summary").value("确认前不锁定名额"))
                .andExpect(jsonPath("$.data.result").value(nullValue()))
                .andExpect(jsonPath("$.data.error").value(nullValue()));
    }

    @Test
    void getAndRejectReturnSnapshotsForTheAuthenticatedUser() throws Exception {
        when(agentActionService.get(jwtUserId(), ACTION_ID)).thenReturn(snapshot(AgentActionStatus.PENDING));
        when(agentActionService.reject(jwtUserId(), ACTION_ID)).thenReturn(snapshot(AgentActionStatus.REJECTED));

        mockMvc.perform(authenticatedGet(ITEM, ACTION_ID).param("userId", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        mockMvc.perform(authenticatedPost(REJECT, ACTION_ID).header("X-User-Id", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.status").value("REJECTED"));
    }

    @Test
    void confirmPassesJwtIdentityAndAuthVersionWithoutRequestBody() throws Exception {
        when(agentActionService.confirm(jwtUserId(), ACTION_ID, "0"))
                .thenReturn(snapshot(AgentActionStatus.SUCCEEDED, CONFIRMED_AT, new AgentActionResult(1001L, null), null));

        mockMvc.perform(authenticatedPost(CONFIRM, ACTION_ID).header("X-User-Id", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.confirmedAt").value(CONFIRMED_AT.toString()))
                .andExpect(jsonPath("$.data.result.reservationOrderId").value(1001))
                .andExpect(jsonPath("$.data.error").value(nullValue()));

        verify(agentActionService).confirm(jwtUserId(), ACTION_ID, "0");
    }

    @Test
    void confirmSerializesBusinessFailureAsAnOkSnapshot() throws Exception {
        var error = new AgentActionError("CONFLICT", "场次名额已满");
        when(agentActionService.confirm(jwtUserId(), ACTION_ID, "0"))
                .thenReturn(snapshot(AgentActionStatus.FAILED, CONFIRMED_AT, null, error));

        mockMvc.perform(authenticatedPost(CONFIRM, ACTION_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.confirmedAt").value(CONFIRMED_AT.toString()))
                .andExpect(jsonPath("$.data.result").value(nullValue()))
                .andExpect(jsonPath("$.data.error.code").value(error.code()))
                .andExpect(jsonPath("$.data.error.message").value(error.message()));
    }

    @ParameterizedTest
    @EnumSource(value = AgentActionStatus.class, names = {"EXECUTING", "UNKNOWN"})
    void confirmReturnsAcceptedAndGetReturnsOkForAnOpenAction(AgentActionStatus state) throws Exception {
        var response = snapshot(state, CONFIRMED_AT, null, null);
        when(agentActionService.confirm(jwtUserId(), ACTION_ID, "0")).thenReturn(response);
        when(agentActionService.get(jwtUserId(), ACTION_ID)).thenReturn(response);

        mockMvc.perform(authenticatedPost(CONFIRM, ACTION_ID))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.actionId").value(ACTION_ID))
                .andExpect(jsonPath("$.data.status").value(state.name()))
                .andExpect(jsonPath("$.data.confirmedAt").value(CONFIRMED_AT.toString()))
                .andExpect(jsonPath("$.data.result").value(nullValue()))
                .andExpect(jsonPath("$.data.error").value(nullValue()));

        mockMvc.perform(authenticatedGet(ITEM, ACTION_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value(state.name()));
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"BAD_REQUEST", "UNAUTHORIZED", "NOT_FOUND", "CONFLICT"})
    void confirmReturnsUnifiedBusinessErrors(ErrorCode errorCode) throws Exception {
        when(agentActionService.confirm(jwtUserId(), ACTION_ID, "0")).thenThrow(new BusinessException(errorCode));

        mockMvc.perform(authenticatedPost(CONFIRM, ACTION_ID))
                .andExpect(status().is(errorCode.getCode()))
                .andExpect(jsonPath("$.code").value(errorCode.getCode()))
                .andExpect(jsonPath("$.message").value(errorCode.getDefaultMessage()))
                .andExpect(jsonPath("$.data").value(nullValue()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"actionType\":\"RESERVE\",\"sessionId\":100}",
            "{\"prepareRequestId\":\" \",\"actionType\":\"RESERVE\",\"sessionId\":100}",
            "{\"prepareRequestId\":\"invalid/one\",\"actionType\":\"RESERVE\",\"sessionId\":100}",
            "{\"prepareRequestId\":\"123456789012345678901234567890123456789012345678901234567890123456789\","
                    + "\"actionType\":\"RESERVE\",\"sessionId\":100}",
            "{\"prepareRequestId\":\"one\",\"sessionId\":100}",
            "{\"prepareRequestId\":\"one\",\"actionType\":\"UNKNOWN\",\"sessionId\":100}",
            "{\"prepareRequestId\":\"one\",\"actionType\":\"RESERVE\"}",
            "{\"prepareRequestId\":\"one\",\"actionType\":\"RESERVE\",\"sessionId\":0}",
            "{\"prepareRequestId\":\"one\",\"actionType\":\"RESERVE\",\"sessionId\":100,\"targetId\":-1}"
    })
    void prepareRejectsInvalidRequestBodies(String body) throws Exception {
        mockMvc.perform(authenticatedPost(ROOT).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").value(nullValue()));

        verifyNoInteractions(agentActionService);
    }

    @Test
    void rejectReturnsTheUnifiedConflictResponse() throws Exception {
        when(agentActionService.reject(jwtUserId(), ACTION_ID))
                .thenThrow(new BusinessException(ErrorCode.CONFLICT, "操作已过期"));

        mockMvc.perform(authenticatedPost(REJECT, ACTION_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("操作已过期"))
                .andExpect(jsonPath("$.data").value(nullValue()));
    }

    @Test
    void allRoutesRequireBearerAuthentication() throws Exception {
        mockMvc.perform(post(ROOT).contentType(MediaType.APPLICATION_JSON).content("""
                        {"prepareRequestId":"one","actionType":"RESERVE","sessionId":100}
                        """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mockMvc.perform(get(ITEM, ACTION_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mockMvc.perform(post(CONFIRM, ACTION_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mockMvc.perform(post(REJECT, ACTION_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(agentActionService);
    }

    private AgentActionResponse snapshot(AgentActionStatus state) {
        return snapshot(state, null, null, null);
    }

    private AgentActionResponse snapshot(AgentActionStatus state, Instant confirmedAt,
                                         AgentActionResult result, AgentActionError error) {
        var card = new AgentActionCard(20L, "城市音乐会", "文化中心",
                CREATED_AT.plusSeconds(3600), CREATED_AT.plusSeconds(7200), 1, "确认前不锁定名额");
        return new AgentActionResponse(ACTION_ID, AgentActionType.RESERVE, 100L, null, state,
                CREATED_AT.plusSeconds(300), confirmedAt, CREATED_AT, card, result, error);
    }
}
