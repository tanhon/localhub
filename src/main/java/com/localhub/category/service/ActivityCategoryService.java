package com.localhub.category.service;

import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.dto.AdminActivityCategoryResponse;
import com.localhub.category.dto.CreateActivityCategoryRequest;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.domain.ActivityCategoryStatus;

import java.util.List;

/**
 * 活动分类业务接口
 */
public interface ActivityCategoryService {

    /**
     * 查询所有启用的分类，并按照展示顺序排列
     *
     * @return 启用的分类列表
     */
    List<ActivityCategoryResponse> listEnabledCategories();

    /**
     * 创建一个默认启用的活动分类
     *
     * @param request 创建分类请求
     * @return 创建后的分类数据
     */
    AdminActivityCategoryResponse createCategory(CreateActivityCategoryRequest request);

    /**
     * 按管理端条件查询分类，结果包含已停用数据及状态
     *
     * @param keyword 分类名称关键字，可为空
     * @param status 分类状态，可为空
     * @return 符合条件的分类列表
     */
    List<AdminActivityCategoryResponse> listCategoriesForAdmin(
            String keyword,
            ActivityCategoryStatus status);

    /**
     * 根据 ID 查询活动分类
     *
     * @param id 分类ID
     * @return 分类数据
     */
    AdminActivityCategoryResponse getCategoryById(Long id);

    /**
     * 修改活动分类
     *
     * @param id 分类ID
     * @param request 修改请求
     * @return 修改后的分类数据
     */
    AdminActivityCategoryResponse updateCategory(Long id, UpdateActivityCategoryRequest request);

    /**
     * 停用活动分类
     *
     * @param id 分类ID
     */
    void disableCategory(Long id);

}
