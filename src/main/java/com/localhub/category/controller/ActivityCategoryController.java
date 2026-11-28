package com.localhub.category.controller;

import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.common.response.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 活动分类接口
 */
@RestController
@RequestMapping("/api/categories")
public class ActivityCategoryController {

    private final ActivityCategoryService activityCategoryService;

    public ActivityCategoryController(ActivityCategoryService activityCategoryService) {
        this.activityCategoryService = activityCategoryService;
    }

    /**
     * 查询启用的活动分类
     *
     * @return 统一分类列表响应
     */
    @GetMapping
    public ApiResponse<List<ActivityCategoryResponse>> listEnabledCategories() {
        return ApiResponse.success(activityCategoryService.listEnabledCategories());
    }
}
