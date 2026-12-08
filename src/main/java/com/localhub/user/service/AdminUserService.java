package com.localhub.user.service;

import com.localhub.common.response.PageResponse;
import com.localhub.user.dto.AdminUserListItemResponse;
import com.localhub.user.dto.AdminUserQuery;
import com.localhub.user.dto.UpdateUserRoleRequest;

/**
 * 管理员账号角色管理业务接口
 */
public interface AdminUserService {

    /**
     * 分页查询平台账号列表
     */
    PageResponse<AdminUserListItemResponse> listUsers(AdminUserQuery query);

    /**
     * 调整目标账号的系统角色（仅支持 USER 与 ORGANIZER 之间切换，禁止修改自身或 ADMIN 账号）
     */
    AdminUserListItemResponse updateUserRole(
            Long operatorId,
            Long targetUserId,
            UpdateUserRoleRequest request
    );
}
