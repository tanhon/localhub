package com.localhub.notification.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.notification.dto.NotificationListItemResponse;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证通知接口参数绑定、校验、Service调用顺序和统一响应，实际归属规则由真实数据库测试补充 */
@WebMvcTest(NotificationController.class)
class NotificationControllerTest extends JwtMvcTestSupport {

    @Override
    protected long jwtUserId() {
        return 7L;
    }

    @MockitoBean
    private NotificationService notificationService;

    @Test
    void listNotifications_shouldUseDefaultsAndIgnoreUnexposedFields() throws Exception {
        var query = new NotificationQuery(null, 1, 10);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));

        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "888")
                        .param("userId", "999").param("dedupKey", "client-supplied"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(10))
                .andExpect(jsonPath("$.data.records").isEmpty());

        verify(notificationService).listNotifications(7L, query);
        verifyNoMoreInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void listNotifications_shouldBindQueryByNameAndReturnPublicFields(int isRead) throws Exception {
        var now = LocalDateTime.of(2026, 10, 24, 12, 0);
        var query = new NotificationQuery(isRead, 2, 1);
        var notification = new NotificationListItemResponse(
                1001L, "WAITLIST_SUCCESS", "候补成功", "周末摄影活动已预约成功",
                "RESERVATION_ORDER", 901L, isRead, isRead == 1 ? now : null, now);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(2, 2, 1, List.of(notification)));

        // 故意不按record参数顺序提供，验证绑定依据名称而不是URL中的顺序
        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "7")
                        .param("pageSize", "1").param("isRead", String.valueOf(isRead))
                        .param("pageNum", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value(1001))
                .andExpect(jsonPath("$.data.records[0].title").value("候补成功"))
                .andExpect(jsonPath("$.data.records[0].content").value("周末摄影活动已预约成功"))
                .andExpect(jsonPath("$.data.records[0].bizType").value("RESERVATION_ORDER"))
                .andExpect(jsonPath("$.data.records[0].bizId").value(901))
                .andExpect(jsonPath("$.data.records[0].isRead").value(isRead))
                .andExpect(jsonPath("$.data.records[0].createdAt").value("2026-10-24T12:00:00"))
                .andExpect(jsonPath("$.data.records[0].userId").doesNotExist())
                .andExpect(jsonPath("$.data.records[0].dedupKey").doesNotExist())
                .andExpect(jsonPath("$.data.records[0].updatedAt").doesNotExist());

        verify(notificationService).listNotifications(7L, query);
    }

    @ParameterizedTest
    @CsvSource({"pageNum,0", "pageNum,-1", "pageNum,abc",
            "pageSize,0", "pageSize,-1", "pageSize,101", "pageSize,abc",
            "isRead,-1", "isRead,2", "isRead,abc"})
    void listNotifications_shouldRejectInvalidQueryBeforeCallingService(
            String parameter, String value) throws Exception {
        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "7")
                        .param(parameter, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void listNotifications_shouldIgnoreMalformedLegacyIdentity(String userId) throws Exception {
        var query = new NotificationQuery(null, 1, 10);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));
        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", userId))
                .andExpect(status().isOk());

        verify(notificationService).listNotifications(7L, query);
    }

    @Test
    void listNotifications_shouldTranslateMissingIdentityToUnauthorized() throws Exception {
        mockMvc.perform(get("/api/notifications").header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(notificationService);
    }

    @Test
    void listNotifications_shouldAcceptMaximumPageSizeAndLargePageNumber() throws Exception {
        var query = new NotificationQuery(null, Integer.MAX_VALUE, 100);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(0, query.pageNum(), 100, List.of()));

        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "7")
                        .param("pageNum", String.valueOf(Integer.MAX_VALUE)).param("pageSize", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pageSize").value(100));

        verify(notificationService).listNotifications(7L, query);
    }

    @Test
    void listNotifications_shouldNotReadJsonBodyAsModelAttribute() throws Exception {
        var query = new NotificationQuery(null, 1, 10);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));

        // 只用于证明绑定来源，正常GET筛选应把参数写在URL中，不发送JSON请求体
        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pageNum\":2,\"pageSize\":1,\"isRead\":0}"))
                .andExpect(status().isOk());

        verify(notificationService).listNotifications(7L, query);
    }

    @Test
    void listNotifications_shouldIgnoreParameterNamesNotPresentInQuery() throws Exception {
        var query = new NotificationQuery(null, 1, 10);
        when(notificationService.listNotifications(7L, query))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));

        mockMvc.perform(authenticatedGet("/api/notifications").header("X-User-Id", "7")
                        .param("page", "2"))
                .andExpect(status().isOk());

        verify(notificationService).listNotifications(7L, query);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 3})
    void countUnread_shouldReturnCurrentUserCount(long count) throws Exception {
        when(notificationService.countUnread(7L)).thenReturn(count);

        mockMvc.perform(authenticatedGet("/api/notifications/unread-count").header("X-User-Id", "7")
                        .param("userId", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(count));

        verify(notificationService).countUnread(7L);
        verifyNoMoreInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void countUnread_shouldIgnoreMalformedLegacyIdentity(String userId) throws Exception {
        mockMvc.perform(authenticatedGet("/api/notifications/unread-count").header("X-User-Id", userId))
                .andExpect(status().isOk());

        verify(notificationService).countUnread(7L);
    }

    @Test
    void countUnread_shouldRejectMissingIdentity() throws Exception {
        mockMvc.perform(get("/api/notifications/unread-count").header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(notificationService);
    }

    @Test
    void markRead_shouldPassUserIdBeforeNotificationIdAndNeedNoBody() throws Exception {
        mockMvc.perform(authenticatedPost("/api/notifications/{notificationId}/read", 1001)
                        .header("X-User-Id", "888").param("userId", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isEmpty());

        // 两种ID故意不同，避免参数传反后恰好因值相同而漏测
        verify(notificationService).markRead(7L, 1001L);
        verifyNoMoreInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void markRead_shouldRejectInvalidNotificationId(String notificationId) throws Exception {
        mockMvc.perform(authenticatedPost("/api/notifications/{notificationId}/read", notificationId)
                        .header("X-User-Id", "7"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(notificationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void markRead_shouldIgnoreMalformedLegacyIdentity(String userId) throws Exception {
        mockMvc.perform(authenticatedPost("/api/notifications/{notificationId}/read", 1001)
                        .header("X-User-Id", userId))
                .andExpect(status().isOk());

        verify(notificationService).markRead(7L, 1001L);
    }

    @Test
    void markRead_shouldRejectMissingIdentity() throws Exception {
        mockMvc.perform(post("/api/notifications/{notificationId}/read", 1001).header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(notificationService);
    }

    @ParameterizedTest
    @CsvSource({"NOT_FOUND,404", "CONFLICT,409"})
    void markRead_shouldTranslateBusinessFailure(String errorName, int httpStatus) throws Exception {
        doThrow(new BusinessException(ErrorCode.valueOf(errorName), "测试业务错误"))
                .when(notificationService).markRead(7L, 1001L);

        mockMvc.perform(authenticatedPost("/api/notifications/{notificationId}/read", 1001)
                        .header("X-User-Id", "7"))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code").value(httpStatus));
    }
}
