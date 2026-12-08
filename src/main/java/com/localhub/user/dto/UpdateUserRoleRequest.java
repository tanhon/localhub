package com.localhub.user.dto;

import com.localhub.user.domain.SystemRole;
import jakarta.validation.constraints.NotNull;

/**
 * 管理员调整账号角色的请求，仅允许在 USER 与 ORGANIZER 之间切换
 */
public record UpdateUserRoleRequest(
        @NotNull(message = "目标角色不能为空")
        SystemRole role
) {
}
