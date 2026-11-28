package com.localhub.category.controller;

import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.dto.AdminActivityCategoryResponse;
import com.localhub.category.dto.CreateActivityCategoryRequest;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.common.response.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理端活动分类接口
 */
@RestController
@RequestMapping("/api/admin/categories")
@Validated
public class AdminActivityCategoryController {

    private final ActivityCategoryService activityCategoryService;

    public AdminActivityCategoryController(ActivityCategoryService activityCategoryService) {
        this.activityCategoryService = activityCategoryService;
    }

    /**
     * 创建活动分类
     *
     * @param request 创建分类请求
     * @return 统一创建结果
     */
    @PostMapping
    public ApiResponse<AdminActivityCategoryResponse> createCategory(
            @Valid @RequestBody CreateActivityCategoryRequest request) {
        return ApiResponse.success(activityCategoryService.createCategory(request));
    }

    /**
     * 查询管理端分类列表，可选择按名称和状态过滤
     *
     * @param keyword 分类名称关键字，可为空
     * @param status 分类状态，可为空
     * @return 统一分类列表响应
     */
    @GetMapping
    public ApiResponse<List<AdminActivityCategoryResponse>> listCategories(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) ActivityCategoryStatus status) {
        return ApiResponse.success(
                activityCategoryService.listCategoriesForAdmin(keyword, status)
        );
    }

    /**
     * 查询一个分类，供管理端编辑页面回显数据
     *
     * @param id 分类ID
     * @return 统一分类详情响应
     */
    @GetMapping("/{id}")
    public ApiResponse<AdminActivityCategoryResponse> getCategory(
            @Positive(message = "分类ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(activityCategoryService.getCategoryById(id));
    }

    /**
     * 完整修改一个分类
     *
     * @param id 分类ID
     * @param request 修改分类请求
     * @return 统一修改结果
     */
    @PutMapping("/{id}")
    public ApiResponse<AdminActivityCategoryResponse> updateCategory(
            @Positive(message = "分类ID必须大于0") @PathVariable Long id,
            @Valid @RequestBody UpdateActivityCategoryRequest request) {
        return ApiResponse.success(activityCategoryService.updateCategory(id, request));
    }

    /**
     * 停用分类
     *
     * @param id 分类ID
     * @return 不携带数据的成功响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> disableCategory(
            @Positive(message = "分类ID必须大于0") @PathVariable Long id) {
        activityCategoryService.disableCategory(id);
        return ApiResponse.success();
    }
}
