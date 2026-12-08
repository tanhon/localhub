package com.localhub.activity.controller;

import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.dto.PublicActivityListItemResponse;
import com.localhub.activity.dto.PublicActivityQuery;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitysession.dto.PublicActivitySessionResponse;
import com.localhub.common.response.PageResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ActivityController.class)
@DisplayName("普通用户活动查询接口")
class ActivityControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ActivityService activityService;

    @Test
    @DisplayName("筛选参数合法时返回公开活动分页数据")
    void listActivities_shouldBindFiltersAndReturnPage() throws Exception {
        PublicActivityListItemResponse item = new PublicActivityListItemResponse(
                100L,
                "城市夏日音乐节",
                "面向年轻人的户外音乐活动",
                "/images/music.jpg",
                1L,
                "音乐",
                2L,
                "锦江青年剧场",
                "成都",
                "锦江区",
                "红星路三段88号",
                LocalDateTime.of(2026, 9, 2, 19, 30),
                true
        );
        when(activityService.listPublishedActivities(any(PublicActivityQuery.class)))
                .thenReturn(PageResponse.of(13, 1, 12, List.of(item)));

        mockMvc.perform(get("/api/activities")
                        .param("keyword", "音乐")
                        .param("categoryId", "1")
                        .param("city", "成都")
                        .param("district", "锦江区")
                        .param("beginDate", "2026-09-01")
                        .param("endDate", "2026-09-03")
                        .param("pageNum", "1")
                        .param("pageSize", "12")
                        .param("hotOnly", "true")
                        .param("sort", "TIME"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(13))
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value(100))
                .andExpect(jsonPath("$.data.records[0].title").value("城市夏日音乐节"))
                .andExpect(jsonPath("$.data.records[0].categoryName").value("音乐"))
                .andExpect(jsonPath("$.data.records[0].venueName").value("锦江青年剧场"))
                .andExpect(jsonPath("$.data.records[0].city").value("成都"))
                .andExpect(jsonPath("$.data.records[0].hasHotSession").value(true));

        ArgumentCaptor<PublicActivityQuery> captor =
                ArgumentCaptor.forClass(PublicActivityQuery.class);
        verify(activityService).listPublishedActivities(captor.capture());
        PublicActivityQuery query = captor.getValue();
        assertAll(
                () -> assertEquals("音乐", query.keyword()),
                () -> assertEquals(1L, query.categoryId()),
                () -> assertEquals("成都", query.city()),
                () -> assertEquals("锦江区", query.district()),
                () -> assertEquals(LocalDate.of(2026, 9, 1), query.beginDate()),
                () -> assertEquals(LocalDate.of(2026, 9, 3), query.endDate()),
                () -> assertEquals(1, query.pageNum()),
                () -> assertEquals(12, query.pageSize()),
                () -> assertEquals(Boolean.TRUE, query.hotOnly()),
                () -> assertEquals(com.localhub.activity.dto.PublicActivitySort.TIME, query.sort())
        );
    }

    @Test
    @DisplayName("未传分页参数时使用公开列表默认值")
    void listActivities_shouldUseDefaults_whenPaginationIsMissing() throws Exception {
        when(activityService.listPublishedActivities(any(PublicActivityQuery.class)))
                .thenReturn(PageResponse.of(0, 1, 12, List.of()));

        mockMvc.perform(get("/api/activities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(12));

        ArgumentCaptor<PublicActivityQuery> captor =
                ArgumentCaptor.forClass(PublicActivityQuery.class);
        verify(activityService).listPublishedActivities(captor.capture());
        assertAll(
                () -> assertEquals(1, captor.getValue().pageNum()),
                () -> assertEquals(12, captor.getValue().pageSize()),
                () -> assertEquals(Boolean.FALSE, captor.getValue().hotOnly()),
                () -> assertEquals(com.localhub.activity.dto.PublicActivitySort.HOT_FIRST, captor.getValue().sort())
        );
    }

    @Test
    @DisplayName("每页数量超过上限时返回400")
    void listActivities_shouldReturnBadRequest_whenPageSizeExceedsLimit() throws Exception {
        mockMvc.perform(get("/api/activities")
                        .param("pageSize", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("每页数量不能超过100"));

        verify(activityService, never())
                .listPublishedActivities(any(PublicActivityQuery.class));
    }

    @Test
    @DisplayName("日期格式不正确时返回400")
    void listActivities_shouldReturnBadRequest_whenDateFormatIsInvalid() throws Exception {
        mockMvc.perform(get("/api/activities")
                        .param("beginDate", "2026/09/01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求参数格式不正确"));

        verify(activityService, never())
                .listPublishedActivities(any(PublicActivityQuery.class));
    }

    @Test
    @DisplayName("根据ID返回活动、场馆和公开场次")
    void getActivityDetail_shouldReturnCombinedDetail_whenIdIsValid() throws Exception {
        PublicActivitySessionResponse session = new PublicActivitySessionResponse(
                1000L,
                LocalDateTime.of(2026, 9, 2, 19, 30),
                LocalDateTime.of(2026, 9, 2, 21, 30),
                LocalDateTime.of(2026, 8, 20, 10, 0),
                LocalDateTime.of(2026, 9, 2, 18, 30),
                "二层A厅",
                200,
                80
        );
        PublicActivityDetailResponse detail = new PublicActivityDetailResponse(
                100L,
                "城市夏日音乐节",
                "面向年轻人的户外音乐活动",
                "这里是活动详细介绍",
                "/images/music.jpg",
                1L,
                "音乐",
                "/icons/music.svg",
                2L,
                "锦江青年剧场",
                "成都",
                "锦江区",
                "红星路三段88号",
                "场馆东门旁",
                "028-12345678",
                LocalDateTime.of(2026, 8, 1, 10, 0),
                List.of(session)
        );
        when(activityService.getPublishedActivityDetail(100L)).thenReturn(detail);

        mockMvc.perform(get("/api/activities/100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.title").value("城市夏日音乐节"))
                .andExpect(jsonPath("$.data.categoryName").value("音乐"))
                .andExpect(jsonPath("$.data.venueName").value("锦江青年剧场"))
                .andExpect(jsonPath("$.data.sessions[0].id").value(1000))
                .andExpect(jsonPath("$.data.sessions[0].locationDetail").value("二层A厅"))
                .andExpect(jsonPath("$.data.sessions[0].remainingCapacity").value(80));

        verify(activityService).getPublishedActivityDetail(100L);
    }

    @Test
    @DisplayName("活动ID不合法时返回400")
    void getActivityDetail_shouldReturnBadRequest_whenIdIsNotPositive() throws Exception {
        mockMvc.perform(get("/api/activities/0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("活动ID必须大于0"));

        verify(activityService, never()).getPublishedActivityDetail(anyLong());
    }
}
