package com.localhub.activity.controller;

import com.localhub.activity.dto.AdminActivityListItemResponse;
import com.localhub.activity.dto.AdminActivityQuery;
import com.localhub.activity.dto.AdminActivityResponse;
import com.localhub.activity.dto.CreateActivityRequest;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.service.ActivityService;
import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端活动接口，由安全过滤链统一检查ADMIN角色
 */
@RestController
@RequestMapping("/api/admin/activities")
@Validated
public class AdminActivityController {

    private final ActivityService activityService;

    public AdminActivityController(ActivityService activityService) {
        this.activityService = activityService;
    }

    /**
     * 创建草稿活动，创建者取自已验证的JWT，管理员权限需由访问规则另行检查
     *
     * @param jwt Spring Security认证通过后的JWT身份信息，认证不等于具有管理员权限
     * @param request 活动基础信息，不允许通过请求体指定创建者
     * @return 创建后的草稿活动
     */
    @PostMapping
    public ApiResponse<AdminActivityResponse> createDraft(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateActivityRequest request
    ) {
        Long creatorId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(activityService.createDraft(
                creatorId,
                request
        ));
    }

    /**
     * 按条件分页查询活动
     *
     * @param query 查询和分页条件
     * @return 统一活动分页响应
     */
    @GetMapping
    public ApiResponse<PageResponse<AdminActivityListItemResponse>> listActivities(
            @Valid @ModelAttribute AdminActivityQuery query) {
        return ApiResponse.success(activityService.listActivitiesForAdmin(query));
    }

    /**
     * 查询管理端活动详情
     *
     * @param id 活动ID
     * @return 统一活动详情响应
     */
    @GetMapping("/{id}")
    public ApiResponse<AdminActivityResponse> getActivity(
            @Positive(message = "活动ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(activityService.getActivityForAdmin(id));
    }

    /**
     * 物理删除草稿活动及其场次
     *
     * @param id 活动ID
     * @return 不携带数据的成功响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> deleteDraft(
            @Positive(message = "活动ID必须大于0") @PathVariable Long id) {
        activityService.deleteDraft(id);
        return ApiResponse.success();
    }

    /**
     * 按活动状态局部修改允许变更的信息
     *
     * @param id 活动ID
     * @param request 局部修改请求
     * @param jwt 已认证的管理员身份，重要变更操作人不得取自请求体
     * @return 统一修改结果
     */
    @PatchMapping("/{id}")
    public ApiResponse<AdminActivityResponse> updateActivity(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long id,
            @Valid @RequestBody UpdateActivityRequest request
    ) {
        return ApiResponse.success(activityService.updateActivity(
                id,
                request,
                Long.valueOf(jwt.getSubject())
        ));
    }

    /**
     * 发布符合条件的草稿活动
     *
     * @param id 活动ID
     * @return 统一发布结果
     */
    @PostMapping("/{id}/publish")
    public ApiResponse<AdminActivityResponse> publishActivity(
            @Positive(message = "活动ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(activityService.publishActivity(id));
    }

    /**
     * 取消已发布活动及其尚未开始的正常场次
     *
     * @param id 活动ID
     * @return 统一取消结果
     */
    @PostMapping("/{id}/cancel")
    public ApiResponse<AdminActivityResponse> cancelActivity(
            @Positive(message = "活动ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(activityService.cancelActivity(id));
    }
}
