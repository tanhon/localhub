package com.localhub.activitysession.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.dto.AdminActivitySessionResponse;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.service.ActivitySessionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实ADMIN令牌验证原有参数绑定和业务响应 */
@WebMvcTest(AdminActivitySessionController.class)
@DisplayName("管理端活动场次接口")
class AdminActivitySessionControllerTest extends JwtMvcTestSupport {

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }


    @MockitoBean
    private ActivitySessionService activitySessionService;

    @Test
    @DisplayName("合法请求创建活动场次时返回统一成功响应")
    void createSession_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(activitySessionService.createSession(
                eq(10L),
                any(CreateActivitySessionRequest.class)
        )).thenReturn(response(100L));

        mockMvc.perform(authenticatedPost("/api/admin/activities/10/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "startTime": "2026-10-01T19:30:00",
                                  "endTime": "2026-10-01T21:30:00",
                                  "bookingStartTime": "2026-09-01T09:00:00",
                                  "bookingEndTime": "2026-09-30T18:00:00",
                                  "locationDetail": "二层A厅",
                                  "capacity": 100
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.activityId").value(10))
                .andExpect(jsonPath("$.data.capacity").value(100))
                .andExpect(jsonPath("$.data.remainingCapacity").value(100))
                .andExpect(jsonPath("$.data.status").value("SCHEDULED"));

        verify(activitySessionService).createSession(
                eq(10L),
                any(CreateActivitySessionRequest.class)
        );
    }

    @Test
    @DisplayName("查询活动场次时返回场次列表")
    void listSessions_shouldReturnSessionList() throws Exception {
        when(activitySessionService.listSessionsForAdmin(10L))
                .thenReturn(List.of(response(100L), response(101L)));

        mockMvc.perform(authenticatedGet("/api/admin/activities/10/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(100))
                .andExpect(jsonPath("$.data[1].id").value(101));

        verify(activitySessionService).listSessionsForAdmin(10L);
    }

    @Test
    @DisplayName("场次总名额不合法时返回400且不调用Service")
    void createSession_shouldReturnBadRequest_whenCapacityIsNotPositive() throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities/10/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "startTime": "2026-10-01T19:30:00",
                                  "endTime": "2026-10-01T21:30:00",
                                  "bookingStartTime": "2026-09-01T09:00:00",
                                  "bookingEndTime": "2026-09-30T18:00:00",
                                  "capacity": 0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("场次总名额必须大于0"));

        verify(activitySessionService, never()).createSession(
                eq(10L),
                any(CreateActivitySessionRequest.class)
        );
    }

    @Test
    @DisplayName("活动ID不合法时返回400且不调用Service")
    void listSessions_shouldReturnBadRequest_whenActivityIdIsNotPositive() throws Exception {
        mockMvc.perform(authenticatedGet("/api/admin/activities/0/sessions"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verify(activitySessionService, never()).listSessionsForAdmin(0L);
    }

    @Test
    @DisplayName("删除草稿场次时返回不携带数据的成功响应")
    void deleteDraftSession_shouldReturnSuccess() throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/activities/10/sessions/100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(activitySessionService).deleteDraftSession(10L, 100L);
    }

    @Test
    @DisplayName("活动ID不合法时删除草稿场次返回400")
    void deleteDraftSession_shouldReturnBadRequest_whenActivityIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/activities/0/sessions/100"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动ID必须大于0"));

        verify(activitySessionService, never()).deleteDraftSession(0L, 100L);
    }

    @Test
    @DisplayName("场次ID不合法时删除草稿场次返回400")
    void deleteDraftSession_shouldReturnBadRequest_whenSessionIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/activities/10/sessions/0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("场次ID必须大于0"));

        verify(activitySessionService, never()).deleteDraftSession(10L, 0L);
    }

    @Test
    @DisplayName("合法请求完整修改场次时返回修改后的数据")
    void updateSession_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(activitySessionService.updateSession(
                eq(10L),
                eq(100L),
                any(UpdateActivitySessionRequest.class), eq(jwtUserId())
        )).thenReturn(response(100L));

        mockMvc.perform(authenticatedPut("/api/admin/activities/10/sessions/100")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "startTime": "2026-10-01T19:30:00",
                                  "endTime": "2026-10-01T21:30:00",
                                  "bookingStartTime": "2026-09-01T09:00:00",
                                  "bookingEndTime": "2026-09-30T18:00:00",
                                  "locationDetail": "二层A厅",
                                  "capacity": 100
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.activityId").value(10))
                .andExpect(jsonPath("$.data.status").value("SCHEDULED"));

        verify(activitySessionService).updateSession(
                eq(10L),
                eq(100L),
                any(UpdateActivitySessionRequest.class), eq(jwtUserId())
        );
    }

    @Test
    @DisplayName("场次ID不合法时修改请求返回400")
    void updateSession_shouldReturnBadRequest_whenSessionIdIsNotPositive() throws Exception {
        mockMvc.perform(authenticatedPut("/api/admin/activities/10/sessions/0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "startTime": "2026-10-01T19:30:00",
                                  "endTime": "2026-10-01T21:30:00",
                                  "bookingStartTime": "2026-09-01T09:00:00",
                                  "bookingEndTime": "2026-09-30T18:00:00",
                                  "capacity": 100
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("场次ID必须大于0"));

        verify(activitySessionService, never()).updateSession(
                eq(10L),
                eq(0L),
                any(UpdateActivitySessionRequest.class), eq(jwtUserId())
        );
    }

    @Test
    @DisplayName("取消活动场次时返回取消后的数据")
    void cancelSession_shouldReturnCancelledSession() throws Exception {
        when(activitySessionService.cancelSession(10L, 100L))
                .thenReturn(response(100L, ActivitySessionStatus.CANCELLED));

        mockMvc.perform(authenticatedPost("/api/admin/activities/10/sessions/100/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.activityId").value(10))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.capacity").value(100))
                .andExpect(jsonPath("$.data.remainingCapacity").value(100));

        verify(activitySessionService).cancelSession(10L, 100L);
    }

    @Test
    @DisplayName("场次ID不合法时取消请求返回400")
    void cancelSession_shouldReturnBadRequest_whenSessionIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities/10/sessions/0/cancel"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("场次ID必须大于0"));

        verify(activitySessionService, never()).cancelSession(10L, 0L);
    }

    private AdminActivitySessionResponse response(Long id) {
        return response(id, ActivitySessionStatus.SCHEDULED);
    }

    private AdminActivitySessionResponse response(
            Long id,
            ActivitySessionStatus status) {
        return new AdminActivitySessionResponse(
                id,
                10L,
                LocalDateTime.of(2026, 10, 1, 19, 30),
                LocalDateTime.of(2026, 10, 1, 21, 30),
                LocalDateTime.of(2026, 9, 1, 9, 0),
                LocalDateTime.of(2026, 9, 30, 18, 0),
                "二层A厅",
                100,
                100,
                status,
                LocalDateTime.of(2026, 8, 30, 14, 0),
                LocalDateTime.of(2026, 8, 30, 14, 0)
        );
    }
}
