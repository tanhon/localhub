package com.localhub.waitlist.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.dto.WaitlistListItemResponse;
import com.localhub.waitlist.service.WaitlistService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 普通用户候补接口，用户身份统一取自Spring Security验证后的JWT */
@RestController
@RequestMapping("/api/waitlists")
@Validated
public class WaitlistController {
    private final WaitlistService waitlistService;

    public WaitlistController(WaitlistService waitlistService) {
        this.waitlistService = waitlistService;
    }

    /**
     * 查询自己的候补历史，用户身份不接受URL参数指定
     *
     * @param jwt Spring Security认证通过后的JWT身份信息
     * @param query URL中的状态和分页参数
     * @return 统一候补分页响应
     */
    @GetMapping
    public ApiResponse<PageResponse<WaitlistListItemResponse>> listWaitlists(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @ModelAttribute WaitlistQuery query) {
        Long  userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(waitlistService.listWaitlists(userId, query));
    }

    /**
     * 取消当前用户的候补，无需请求体
     *
     * @param jwt Spring Security认证通过后的JWT身份信息
     * @param entryId 要退出的候补ID
     * @return 更新后的候补结果
     */
    @PostMapping("/{entryId}/cancel")
    public ApiResponse<WaitlistResponse> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "候补ID必须大于0") @PathVariable Long entryId) {
        Long  userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(waitlistService.cancel(userId, entryId, jwt.getClaimAsString("auth_version")));
    }

    /**
     * 申请候补，由Service判断当前是否允许进入队列
     *
     * @param jwt Spring Security认证通过后的JWT身份信息
     * @param request 用户选择的场次
     * @return 统一候补响应
     */
    @PostMapping
    public ApiResponse<WaitlistResponse> apply(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateWaitlistRequest request) {
        Long  userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(waitlistService.apply(userId, request, jwt.getClaimAsString("auth_version")));
    }
}
