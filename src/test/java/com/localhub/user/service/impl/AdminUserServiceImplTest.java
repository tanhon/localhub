package com.localhub.user.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.dto.AdminUserQuery;
import com.localhub.user.dto.UpdateUserRoleRequest;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminUserServiceImplTest {

    @Mock
    private AppUserMapper appUserMapper;

    private AdminUserServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AdminUserServiceImpl(appUserMapper);
    }

    @Test
    void listUsers_shouldTrimKeywordAndMapPage() {
        AppUser user = buildUser(5L, "alice@localhub.test", "Alice", SystemRole.ORGANIZER);
        when(appUserMapper.countForAdmin(any(AdminUserQuery.class))).thenReturn(1L);
        when(appUserMapper.selectPageForAdmin(any(AdminUserQuery.class), eq(0L)))
                .thenReturn(List.of(user));

        var page = service.listUsers(new AdminUserQuery("  alice ", SystemRole.ORGANIZER, 1, 20));

        assertEquals(1L, page.total());
        assertEquals(1, page.records().size());
        assertEquals("alice@localhub.test", page.records().getFirst().email());
        assertEquals(SystemRole.ORGANIZER, page.records().getFirst().systemRole());
    }

    @Test
    void updateUserRole_shouldPromoteUserToOrganizer() {
        AppUser before = buildUser(5L, "alice@localhub.test", "Alice", SystemRole.USER);
        AppUser after = buildUser(5L, "alice@localhub.test", "Alice", SystemRole.ORGANIZER);
        when(appUserMapper.selectByIdForUpdate(5L)).thenReturn(before, after);
        when(appUserMapper.updateSystemRole(5L, SystemRole.ORGANIZER)).thenReturn(1);

        var result = service.updateUserRole(1L, 5L, new UpdateUserRoleRequest(SystemRole.ORGANIZER));

        assertEquals(SystemRole.ORGANIZER, result.systemRole());
        verify(appUserMapper).updateSystemRole(5L, SystemRole.ORGANIZER);
    }

    @Test
    void updateUserRole_shouldReturnIdempotentlyWhenRoleUnchanged() {
        AppUser existing = buildUser(5L, "alice@localhub.test", "Alice", SystemRole.ORGANIZER);
        when(appUserMapper.selectByIdForUpdate(5L)).thenReturn(existing);

        var result = service.updateUserRole(1L, 5L, new UpdateUserRoleRequest(SystemRole.ORGANIZER));

        assertEquals(SystemRole.ORGANIZER, result.systemRole());
        verify(appUserMapper, never()).updateSystemRole(5L, SystemRole.ORGANIZER);
    }

    @Test
    void updateUserRole_shouldRejectSelfModification() {
        var ex = assertThrows(
                BusinessException.class,
                () -> service.updateUserRole(10L, 10L, new UpdateUserRoleRequest(SystemRole.USER))
        );
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void updateUserRole_shouldRejectPromotingToAdmin() {
        var ex = assertThrows(
                BusinessException.class,
                () -> service.updateUserRole(1L, 5L, new UpdateUserRoleRequest(SystemRole.ADMIN))
        );
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void updateUserRole_shouldRejectModifyingAdminAccount() {
        AppUser admin = buildUser(2L, "boss@localhub.test", "Boss", SystemRole.ADMIN);
        when(appUserMapper.selectByIdForUpdate(2L)).thenReturn(admin);

        var ex = assertThrows(
                BusinessException.class,
                () -> service.updateUserRole(1L, 2L, new UpdateUserRoleRequest(SystemRole.ORGANIZER))
        );
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(appUserMapper, never()).updateSystemRole(eq(2L), any());
    }

    private AppUser buildUser(Long id, String email, String displayName, SystemRole role) {
        AppUser user = new AppUser();
        user.setId(id);
        user.setEmail(email);
        user.setDisplayName(displayName);
        user.setSystemRole(role);
        user.setStatus(AppUserStatus.ENABLED);
        user.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        user.setUpdatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        return user;
    }
}
