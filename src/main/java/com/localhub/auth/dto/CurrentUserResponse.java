package com.localhub.auth.dto;

import com.localhub.user.domain.SystemRole;

/**
 * 当前账户的安全资料，不包含密码哈希、令牌或数据库内部时间字段
 *
 * @param id          当前用户ID
 * @param email       当前账户邮箱
 * @param displayName 当前显示名称
 * @param avatarUrl   当前头像地址，可为空
 * @param systemRole  数据库中的当前系统角色，仅作资料展示，不刷新JWT中的授权角色
 */
public record CurrentUserResponse(
        Long id,
        String email,
        String displayName,
        String avatarUrl,
        SystemRole systemRole
) {
}
