package com.localhub.activity.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.dto.AdminActivityListItemResponse;
import com.localhub.activity.dto.AdminActivityQuery;
import com.localhub.activity.dto.AdminActivityResponse;
import com.localhub.activity.service.ActivityService;
import com.localhub.common.response.PageResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 通过真实JWT过滤链验证管理业务的MVC绑定，当前身份明确为ADMIN
 * 创建草稿的JWT身份适配与访问限制已迁移至AdminActivityAuthenticationTest
 */
@WebMvcTest(AdminActivityController.class)
@DisplayName("管理端活动接口")
class AdminActivityControllerTest extends JwtMvcTestSupport {

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }


    @MockitoBean
    private ActivityService activityService;

    @Test
    @DisplayName("查询参数合法时返回活动分页数据")
    void listActivities_shouldBindQueryAndReturnPage() throws Exception {
        AdminActivityListItemResponse item = new AdminActivityListItemResponse(
                100L,
                1L,
                "音乐",
                2L,
                "城市文化中心",
                10L,
                "城市夏日音乐节",
                "面向年轻人的户外音乐活动",
                "/images/music.jpg",
                ActivityStatus.DRAFT,
                null,
                LocalDateTime.of(2026, 8, 30, 10, 0),
                LocalDateTime.of(2026, 8, 30, 11, 0)
        );
        when(activityService.listActivitiesForAdmin(any(AdminActivityQuery.class)))
                .thenReturn(PageResponse.of(21, 2, 10, List.of(item)));

        mockMvc.perform(authenticatedGet("/api/admin/activities")
                        .param("keyword", "音乐")
                        .param("status", "DRAFT")
                        .param("categoryId", "1")
                        .param("venueId", "2")
                        .param("creatorId", "10")
                        .param("pageNum", "2")
                        .param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(21))
                .andExpect(jsonPath("$.data.totalPages").value(3))
                .andExpect(jsonPath("$.data.pageNum").value(2))
                .andExpect(jsonPath("$.data.pageSize").value(10))
                .andExpect(jsonPath("$.data.records[0].id").value(100))
                .andExpect(jsonPath("$.data.records[0].categoryName").value("音乐"))
                .andExpect(jsonPath("$.data.records[0].venueName").value("城市文化中心"));

        ArgumentCaptor<AdminActivityQuery> captor =
                ArgumentCaptor.forClass(AdminActivityQuery.class);
        verify(activityService).listActivitiesForAdmin(captor.capture());
        AdminActivityQuery query = captor.getValue();
        assertAll(
                () -> assertEquals("音乐", query.keyword()),
                () -> assertEquals(ActivityStatus.DRAFT, query.status()),
                () -> assertEquals(1L, query.categoryId()),
                () -> assertEquals(2L, query.venueId()),
                () -> assertEquals(10L, query.creatorId()),
                () -> assertEquals(2, query.pageNum()),
                () -> assertEquals(10, query.pageSize())
        );
    }

    @Test
    @DisplayName("每页数量超过上限时返回400")
    void listActivities_shouldReturnBadRequest_whenPageSizeExceedsLimit() throws Exception {
        mockMvc.perform(authenticatedGet("/api/admin/activities")
                        .param("pageSize", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("每页数量不能超过100"));

        verify(activityService, never())
                .listActivitiesForAdmin(any(AdminActivityQuery.class));
    }

    @Test
    @DisplayName("取消活动时返回取消后的活动数据")
    void cancelActivity_shouldReturnCancelledActivity() throws Exception {
        when(activityService.cancelActivity(100L))
                .thenReturn(cancelledActivityResponse());

        mockMvc.perform(authenticatedPost("/api/admin/activities/100/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        verify(activityService).cancelActivity(100L);
    }

    @Test
    @DisplayName("活动ID不合法时取消请求返回400")
    void cancelActivity_shouldReturnBadRequest_whenActivityIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities/0/cancel"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动ID必须大于0"));

        verify(activityService, never()).cancelActivity(0L);
    }

    @Test
    @DisplayName("发布活动时返回发布后的活动数据")
    void publishActivity_shouldReturnPublishedActivity() throws Exception {
        when(activityService.publishActivity(100L))
                .thenReturn(publishedActivityResponse());

        mockMvc.perform(authenticatedPost("/api/admin/activities/100/publish"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.publishedAt").isNotEmpty());

        verify(activityService).publishActivity(100L);
    }

    @Test
    @DisplayName("活动ID不合法时发布请求返回400")
    void publishActivity_shouldReturnBadRequest_whenActivityIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities/0/publish"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动ID必须大于0"));

        verify(activityService, never()).publishActivity(0L);
    }

    @Test
    @DisplayName("删除草稿活动时返回不携带数据的成功响应")
    void deleteDraft_shouldReturnSuccess() throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/activities/100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(activityService).deleteDraft(100L);
    }

    @Test
    @DisplayName("活动ID不合法时删除草稿请求返回400")
    void deleteDraft_shouldReturnBadRequest_whenActivityIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/activities/0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动ID必须大于0"));

        verify(activityService, never()).deleteDraft(0L);
    }

    @Test
    @DisplayName("局部修改活动时返回修改后的活动数据")
    void updateActivity_shouldReturnUpdatedActivity() throws Exception {
        when(activityService.updateActivity(eq(100L), any(), eq(jwtUserId())))
                .thenReturn(publishedActivityResponse());

        mockMvc.perform(authenticatedPatch("/api/admin/activities/100")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "城市夏日音乐节"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.title").value("城市夏日音乐节"));

        verify(activityService).updateActivity(eq(100L), any(), eq(jwtUserId()));
    }

    @Test
    @DisplayName("活动标题为空白时修改请求返回400")
    void updateActivity_shouldReturnBadRequest_whenTitleIsBlank() throws Exception {
        mockMvc.perform(authenticatedPatch("/api/admin/activities/100")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "   "
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动标题不能为空"));

        verify(activityService, never()).updateActivity(eq(100L), any(), eq(jwtUserId()));
    }

    private AdminActivityResponse cancelledActivityResponse() {
        return new AdminActivityResponse(
                100L,
                1L,
                2L,
                10L,
                "城市夏日音乐节",
                "面向年轻人的户外音乐活动",
                "这里是活动详细介绍",
                "/images/music.jpg",
                ActivityStatus.CANCELLED,
                LocalDateTime.of(2026, 8, 1, 10, 0),
                LocalDateTime.of(2026, 7, 20, 10, 0),
                LocalDateTime.of(2026, 8, 31, 16, 0)
        );
    }

    private AdminActivityResponse publishedActivityResponse() {
        return new AdminActivityResponse(
                100L,
                1L,
                2L,
                10L,
                "城市夏日音乐节",
                "面向年轻人的户外音乐活动",
                "这里是活动详细介绍",
                "/images/music.jpg",
                ActivityStatus.PUBLISHED,
                LocalDateTime.of(2026, 8, 31, 16, 0),
                LocalDateTime.of(2026, 7, 20, 10, 0),
                LocalDateTime.of(2026, 8, 31, 16, 0)
        );
    }
}
