package com.localhub.user.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.common.text.TextNormalizer;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.dto.AdminUserListItemResponse;
import com.localhub.user.dto.AdminUserQuery;
import com.localhub.user.dto.UpdateUserRoleRequest;
import com.localhub.user.mapper.AppUserMapper;
import com.localhub.user.service.AdminUserService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 管理员账号角色管理业务实现
 */
@Service
public class AdminUserServiceImpl implements AdminUserService {

    private final AppUserMapper appUserMapper;

    public AdminUserServiceImpl(AppUserMapper appUserMapper) {
        this.appUserMapper = appUserMapper;
    }

    @Override
    public PageResponse<AdminUserListItemResponse> listUsers(AdminUserQuery query) {
        AdminUserQuery normalizedQuery = query.withKeyword(
                TextNormalizer.trimToNull(query.keyword())
        );

        long total = appUserMapper.countForAdmin(normalizedQuery);
        if (total == 0) {
            return PageResponse.of(0, normalizedQuery.pageNum(), normalizedQuery.pageSize(), List.of());
        }

        List<AdminUserListItemResponse> records = appUserMapper
                .selectPageForAdmin(normalizedQuery, normalizedQuery.offset())
                .stream()
                .map(this::toResponse)
                .toList();

        return PageResponse.of(total, normalizedQuery.pageNum(), normalizedQuery.pageSize(), records);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminUserListItemResponse updateUserRole(
            Long operatorId,
            Long targetUserId,
            UpdateUserRoleRequest request
    ) {
        if (Objects.equals(operatorId, targetUserId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "不能修改当前登录账号的角色");
        }

        SystemRole targetRole = request.role();
        if (targetRole != SystemRole.USER && targetRole != SystemRole.ORGANIZER) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "仅支持在普通用户与主办方之间调整角色");
        }

        AppUser target = appUserMapper.selectByIdForUpdate(targetUserId);
        if (target == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
        }

        if (target.getSystemRole() == SystemRole.ADMIN) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "不能修改管理员账号的角色");
        }

        if (target.getSystemRole() == targetRole) {
            return toResponse(target);
        }

        int updatedRows = appUserMapper.updateSystemRole(targetUserId, targetRole);
        if (updatedRows != 1) {
            throw new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, "更新用户角色失败");
        }

        AppUser updated = appUserMapper.selectByIdForUpdate(targetUserId);
        return toResponse(updated != null ? updated : target);
    }

    private AdminUserListItemResponse toResponse(AppUser user) {
        return new AdminUserListItemResponse(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getSystemRole(),
                user.getStatus(),
                user.getCreatedAt(),
                user.getUpdatedAt()
        );
    }
}
