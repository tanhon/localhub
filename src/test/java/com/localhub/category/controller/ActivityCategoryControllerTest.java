package com.localhub.category.controller;

import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.service.ActivityCategoryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ActivityCategoryController.class)
@DisplayName("公开活动分类接口")
class ActivityCategoryControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ActivityCategoryService activityCategoryService;

    @Test
    @DisplayName("查询启用分类时返回有序列表")
    void listEnabledCategories_shouldReturnCategoryList() throws Exception {
        List<ActivityCategoryResponse> serviceResponse = List.of(
                new ActivityCategoryResponse(1L, "音乐", "/icons/music.svg", 10),
                new ActivityCategoryResponse(2L, "夜生活", "/icons/nightlife.svg", 20)
        );
        when(activityCategoryService.listEnabledCategories()).thenReturn(serviceResponse);

        mockMvc.perform(get("/api/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(1))
                .andExpect(jsonPath("$.data[0].name").value("音乐"))
                .andExpect(jsonPath("$.data[0].sortOrder").value(10))
                .andExpect(jsonPath("$.data[1].id").value(2))
                .andExpect(jsonPath("$.data[1].name").value("夜生活"))
                .andExpect(jsonPath("$.data[1].sortOrder").value(20));

        verify(activityCategoryService).listEnabledCategories();
    }

    @Test
    @DisplayName("没有启用分类时返回空数组")
    void listEnabledCategories_shouldReturnEmptyArray_whenNoCategoryExists() throws Exception {
        when(activityCategoryService.listEnabledCategories()).thenReturn(List.of());

        mockMvc.perform(get("/api/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        verify(activityCategoryService).listEnabledCategories();
    }
}
