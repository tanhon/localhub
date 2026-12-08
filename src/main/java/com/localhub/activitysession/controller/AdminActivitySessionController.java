package com.localhub.activitysession.controller;

import com.localhub.activitysession.dto.AdminActivitySessionResponse;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.common.response.ApiResponse;
import com.localhub.user.domain.SystemRole;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理端活动场次接口
 */
@RestController
@RequestMapping("/api/admin/activities/{activityId}/sessions")
@Validated
public class AdminActivitySessionController {

    private final ActivitySessionService activitySessionService;

    public AdminActivitySessionController(ActivitySessionService activitySessionService) {
        this.activitySessionService = activitySessionService;
    }

    /**
     * 查询指定活动的全部场次
     *
     * @param activityId 活动ID
     * @return 统一场次列表响应
     */
    @GetMapping
    public ApiResponse<List<AdminActivitySessionResponse>> listSessions(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long activityId) {
        if (isAdmin(jwt)) {
            return ApiResponse.success(activitySessionService.listSessionsForAdmin(activityId));
        }
        return ApiResponse.success(activitySessionService.listSessionsForOwner(activityId, actorId(jwt)));
    }

    /**
     * 为未取消的活动创建场次
     *
     * @param activityId 活动ID
     * @param request 创建场次请求
     * @return 统一创建结果
     */
    @PostMapping
    public ApiResponse<AdminActivitySessionResponse> createSession(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long activityId,
            @Valid @RequestBody CreateActivitySessionRequest request
    ) {
        if (isAdmin(jwt)) {
            return ApiResponse.success(activitySessionService.createSession(activityId, request));
        }
        return ApiResponse.success(activitySessionService.createSessionForOwner(activityId, request, actorId(jwt)));
    }

    /**
     * 物理删除草稿活动下的指定场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 不携带数据的成功响应
     */
    @DeleteMapping("/{sessionId}")
    public ApiResponse<Void> deleteDraftSession(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long activityId,
            @Positive(message = "场次ID必须大于0") @PathVariable Long sessionId
    ) {
        if (isAdmin(jwt)) {
            activitySessionService.deleteDraftSession(activityId, sessionId);
        } else {
            activitySessionService.deleteDraftSessionForOwner(activityId, sessionId, actorId(jwt));
        }
        return ApiResponse.success();
    }

    /**
     * 完整修改指定活动下的场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @param request 修改场次请求
     * @param jwt 已认证的操作人身份，用于记录重要变更的操作人
     * @return 统一修改结果
     */
    @PutMapping("/{sessionId}")
    public ApiResponse<AdminActivitySessionResponse> updateSession(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long activityId,
            @Positive(message = "场次ID必须大于0") @PathVariable Long sessionId,
            @Valid @RequestBody UpdateActivitySessionRequest request
    ) {
        Long actorId = actorId(jwt);
        if (isAdmin(jwt)) {
            return ApiResponse.success(
                    activitySessionService.updateSession(activityId, sessionId, request, actorId)
            );
        }
        return ApiResponse.success(
                activitySessionService.updateSessionForOwner(activityId, sessionId, request, actorId)
        );
    }

    /**
     * 取消指定活动下尚未开始的场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 统一取消结果
     */
    @PostMapping("/{sessionId}/cancel")
    public ApiResponse<AdminActivitySessionResponse> cancelSession(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "活动ID必须大于0") @PathVariable Long activityId,
            @Positive(message = "场次ID必须大于0") @PathVariable Long sessionId
    ) {
        if (isAdmin(jwt)) {
            return ApiResponse.success(activitySessionService.cancelSession(activityId, sessionId));
        }
        return ApiResponse.success(activitySessionService.cancelSessionForOwner(activityId, sessionId, actorId(jwt)));
    }

    private Long actorId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }

    private boolean isAdmin(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return roles != null && roles.contains(SystemRole.ADMIN.getDatabaseValue());
    }
}
