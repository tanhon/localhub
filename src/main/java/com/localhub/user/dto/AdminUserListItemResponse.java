package com.localhub.user.dto;

import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;

import java.time.LocalDateTime;

/**
 * 管理端账号列表项响应，严格不包含密码哈希等敏感字段
 */
public record AdminUserListItemResponse(
        Long id,
        String email,
        String displayName,
        SystemRole systemRole,
        AppUserStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
