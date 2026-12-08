package com.localhub.user.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.user.dto.AdminUserListItemResponse;
import com.localhub.user.dto.AdminUserQuery;
import com.localhub.user.dto.UpdateUserRoleRequest;
import com.localhub.user.service.AdminUserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员账号角色接口，由安全过滤链统一限制仅 ADMIN 可访问
 */
@RestController
@RequestMapping("/api/admin/users")
@Validated
public class AdminUserController {

    private final AdminUserService adminUserService;

    public AdminUserController(AdminUserService adminUserService) {
        this.adminUserService = adminUserService;
    }

    @GetMapping
    public ApiResponse<PageResponse<AdminUserListItemResponse>> listUsers(
            @Valid @ModelAttribute AdminUserQuery query
    ) {
        return ApiResponse.success(adminUserService.listUsers(query));
    }

    @PatchMapping("/{id}/role")
    public ApiResponse<AdminUserListItemResponse> updateUserRole(
            @AuthenticationPrincipal Jwt jwt,
            @Positive(message = "用户ID必须大于0") @PathVariable Long id,
            @Valid @RequestBody UpdateUserRoleRequest request
    ) {
        return ApiResponse.success(
                adminUserService.updateUserRole(Long.valueOf(jwt.getSubject()), id, request)
        );
    }
}
