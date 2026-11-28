package com.localhub.notification.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.notification.dto.NotificationListItemResponse;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.service.NotificationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 当前用户的站内通知接口，用户身份统一取自Spring Security验证后的JWT
 */
@RestController
@RequestMapping("/api/notifications")
@Validated
public class NotificationController {

    private final NotificationService notificationService;

    /**
     * 注入通知业务服务
     *
     * @param notificationService 通知业务服务
     */
    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /**
     * 查询当前用户的通知，不自动标记已读
     *
     * @param jwt    Spring Security认证通过后的JWT身份信息
     * @param query  URL中的已读状态和分页参数
     * @return 统一通知分页响应
     */
    @GetMapping
    public ApiResponse<PageResponse<NotificationListItemResponse>> listNotifications(
           @AuthenticationPrincipal Jwt jwt,

            @Valid
            @ModelAttribute
            NotificationQuery query
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(notificationService.listNotifications(userId, query));
    }

    /**
     * 查询当前用户的未读通知数量
     *
     * @param jwt Spring Security认证通过后的JWT身份信息
     * @return 统一未读数量响应
     */
    @GetMapping("unread-count")
    public ApiResponse<Long> countUnread(
           @AuthenticationPrincipal Jwt jwt
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(notificationService.countUnread(userId));
    }

    /**
     * 标记当前用户的通知为已读
     *
     * @param jwt            Spring Security认证通过后的JWT身份信息
     * @param notificationId 通知ID
     * @return 操作成功响应
     */
    @PostMapping("/{notificationId}/read")
    public ApiResponse<Void> markRead(
            @AuthenticationPrincipal Jwt jwt,

            @Positive(message = "通知ID必须大于0")
            @PathVariable
            Long notificationId
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        notificationService.markRead(userId, notificationId);
        return ApiResponse.success();
    }


}
