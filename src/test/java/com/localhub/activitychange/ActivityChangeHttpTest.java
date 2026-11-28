package com.localhub.activitychange;

import com.localhub.activity.controller.AdminActivityController;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitysession.controller.AdminActivitySessionController;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.auth.support.JwtMvcTestSupport;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 只补新增字段的绑定和可信操作人传递，原有权限矩阵不重复测试 */
@WebMvcTest({AdminActivityController.class, AdminActivitySessionController.class})
class ActivityChangeHttpTest extends JwtMvcTestSupport {
    @MockitoBean private ActivityService activities;
    @MockitoBean private ActivitySessionService sessions;

    @Override protected long jwtUserId() {
        return 99L;
    }
    @Override protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }

    @Test
    void relocation_shouldBindNullLocationAndUseJwtOperatorNotForgedFields() throws Exception {
        mockMvc.perform(authenticatedPatch("/api/admin/activities/10")
                .header(
                        "X-User-Id",
                        "999"
                ).param(
                        "operatorId",
                        "999"
                )
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"venueId":21,"reason":"  场馆维修  ","operatorId":999,
                     "sessionLocations":{"30":"三楼301","31":null}}
                    """))
                .andExpect(status().isOk());
        var captor = ArgumentCaptor.forClass(UpdateActivityRequest.class);
        verify(activities).updateActivity(
                eq(10L),
                captor.capture(),
                eq(99L)
        );
        assertEquals(
                "场馆维修",
                captor.getValue().reason()
        );
        assertTrue(captor.getValue().sessionLocations().containsKey(31L));
        assertNull(captor.getValue().sessionLocations().get(31L));
    }

    @Test
    void reason_shouldBeTrimmedBeforeLengthValidation() throws Exception {
        String padding = " ".repeat(210);
        mockMvc.perform(authenticatedPatch("/api/admin/activities/10")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"新名称\",\"reason\":\"" + padding + "原因" + padding + "\"}"))
                .andExpect(status().isOk());
        verify(activities).updateActivity(
                eq(10L),
                argThat(r -> "原因".equals(r.reason())),
                eq(99L)
        );
    }

    @Test
    void invalidMappingKey_shouldBeRejectedBeforeService() throws Exception {
        mockMvc.perform(authenticatedPatch("/api/admin/activities/10")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"venueId\":21,\"reason\":\"原因\",\"sessionLocations\":{\"0\":null}}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(activities);
    }

    @Test
    void sessionChange_shouldPassReasonAndJwtOperator() throws Exception {
        mockMvc.perform(authenticatedPut("/api/admin/activities/10/sessions/30")
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"startTime":"2026-11-05T16:00:00","endTime":"2026-11-05T18:00:00",
                     "bookingStartTime":"2026-11-01T10:00:00","bookingEndTime":"2026-11-04T10:00:00",
                     "locationDetail":"","capacity":5,"reason":"  举办安排调整  "}
                    """))
                .andExpect(status().isOk());
        verify(sessions).updateSession(
                eq(10L),
                eq(30L),
                argThat(r -> "举办安排调整".equals(r.reason())),
                eq(99L)
        );
    }
}
