package com.localhub.activity.controller;

import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.dto.PublicActivityListItemResponse;
import com.localhub.activity.dto.PublicActivityQuery;
import com.localhub.activity.service.ActivityService;
import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 普通用户活动查询接口
 */
@RestController
@RequestMapping("/api/activities")
public class ActivityController {

    private final ActivityService activityService;

    public ActivityController(ActivityService activityService) {
        this.activityService = activityService;
    }

    /**
     * 按条件分页查询已发布活动
     *
     * @param query 筛选与分页条件
     * @return 统一活动分页响应
     */
    @GetMapping
    public ApiResponse<PageResponse<PublicActivityListItemResponse>> listActivities(
            @Valid @ModelAttribute PublicActivityQuery query) {
        return ApiResponse.success(activityService.listPublishedActivities(query));
    }

    /**
     * 根据ID查看已发布活动详情
     *
     * @param id 活动ID
     * @return 活动、分类、场馆和公开场次
     */
    @GetMapping("/{id}")
    public ApiResponse<PublicActivityDetailResponse> getActivityDetail(
            @Positive(message = "活动ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(
                activityService.getPublishedActivityDetail(id)
        );
    }
}
