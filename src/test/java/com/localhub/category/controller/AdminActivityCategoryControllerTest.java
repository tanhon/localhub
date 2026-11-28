package com.localhub.category.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.dto.AdminActivityCategoryResponse;
import com.localhub.category.dto.CreateActivityCategoryRequest;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实ADMIN令牌验证原有参数绑定和业务响应 */
@WebMvcTest(AdminActivityCategoryController.class)
@DisplayName("管理端活动分类接口")
class AdminActivityCategoryControllerTest extends JwtMvcTestSupport {

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }


    @MockitoBean
    private ActivityCategoryService activityCategoryService;

    @Test
    @DisplayName("合法请求创建分类时返回统一成功响应")
    void createCategory_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        AdminActivityCategoryResponse serviceResponse = new AdminActivityCategoryResponse(
                9L,
                "运动健身",
                "/icons/sports.svg",
                90,
                ActivityCategoryStatus.ENABLED
        );
        when(activityCategoryService.createCategory(any(CreateActivityCategoryRequest.class)))
                .thenReturn(serviceResponse);

        mockMvc.perform(authenticatedPost("/api/admin/categories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "运动健身",
                                  "iconUrl": "/icons/sports.svg",
                                  "sortOrder": 90
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.id").value(9))
                .andExpect(jsonPath("$.data.name").value("运动健身"))
                .andExpect(jsonPath("$.data.iconUrl").value("/icons/sports.svg"))
                .andExpect(jsonPath("$.data.sortOrder").value(90))
                .andExpect(jsonPath("$.data.status").value("ENABLED"));

        verify(activityCategoryService)
                .createCategory(any(CreateActivityCategoryRequest.class));
    }

    @Test
    @DisplayName("管理端可以按关键字和状态查询分类")
    void listCategories_shouldReturnMatchingCategories() throws Exception {
        when(activityCategoryService.listCategoriesForAdmin(
                "旧",
                ActivityCategoryStatus.DISABLED
        )).thenReturn(List.of(new AdminActivityCategoryResponse(
                3L,
                "旧分类",
                null,
                30,
                ActivityCategoryStatus.DISABLED
        )));

        mockMvc.perform(authenticatedGet("/api/admin/categories")
                        .param("keyword", "旧")
                        .param("status", "DISABLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(3))
                .andExpect(jsonPath("$.data[0].status").value("DISABLED"));
    }

    @Test
    @DisplayName("状态参数无法转换为枚举时返回400")
    void listCategories_shouldReturnBadRequest_whenStatusIsInvalid() throws Exception {
        mockMvc.perform(authenticatedGet("/api/admin/categories")
                        .param("status", "UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求参数格式不正确"));
    }

    @Test
    @DisplayName("分类名称为空时返回400且不调用Service")
    void createCategory_shouldReturnBadRequest_whenNameIsBlank() throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/categories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "   ",
                                  "iconUrl": "/icons/sports.svg",
                                  "sortOrder": 90
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("分类名称不能为空"));

        verify(activityCategoryService, never())
                .createCategory(any(CreateActivityCategoryRequest.class));
    }

    @Test
    @DisplayName("分类名称重复时返回409统一错误响应")
    void createCategory_shouldReturnConflict_whenNameAlreadyExists() throws Exception {
        when(activityCategoryService.createCategory(any(CreateActivityCategoryRequest.class)))
                .thenThrow(new BusinessException(
                        ErrorCode.CONFLICT,
                        "活动分类名称已存在"
                ));

        mockMvc.perform(authenticatedPost("/api/admin/categories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "音乐",
                                  "iconUrl": "/icons/music.svg",
                                  "sortOrder": 10
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("活动分类名称已存在"));
    }

    @Test
    @DisplayName("根据ID查询分类时返回统一成功响应")
    void getCategory_shouldReturnSuccess_whenCategoryExists() throws Exception {
        when(activityCategoryService.getCategoryById(9L)).thenReturn(
                new AdminActivityCategoryResponse(
                        9L,
                        "运动健身",
                        "/icons/sports.svg",
                        90,
                        ActivityCategoryStatus.ENABLED
                )
        );

        mockMvc.perform(authenticatedGet("/api/admin/categories/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(9))
                .andExpect(jsonPath("$.data.name").value("运动健身"));

        verify(activityCategoryService).getCategoryById(9L);
    }

    @Test
    @DisplayName("合法请求修改分类时返回修改后的数据")
    void updateCategory_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(activityCategoryService.updateCategory(
                eq(9L),
                any(UpdateActivityCategoryRequest.class)
        )).thenReturn(new AdminActivityCategoryResponse(
                9L,
                "户外运动",
                "/icons/outdoor.svg",
                95,
                ActivityCategoryStatus.ENABLED
        ));

        mockMvc.perform(authenticatedPut("/api/admin/categories/9")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "户外运动",
                                  "iconUrl": "/icons/outdoor.svg",
                                  "sortOrder": 95
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(9))
                .andExpect(jsonPath("$.data.name").value("户外运动"));
    }

    @Test
    @DisplayName("停用分类时返回不携带数据的成功响应")
    void disableCategory_shouldReturnSuccess() throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/categories/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(activityCategoryService).disableCategory(9L);
    }

    @Test
    @DisplayName("分类ID不合法时返回400且不调用Service")
    void getCategory_shouldReturnBadRequest_whenIdIsNotPositive() throws Exception {
        mockMvc.perform(authenticatedGet("/api/admin/categories/0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verify(activityCategoryService, never()).getCategoryById(0L);
    }
}
