package com.localhub.auth.service.impl;

import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证当前账户查询，不重复密码核验或重新签发令牌 */
@ExtendWith(MockitoExtension.class)
class AuthServiceCurrentUserTest {
    @Mock private AppUserMapper userMapper;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private JwtTokenIssuer jwtTokenIssuer;
    @InjectMocks private AuthServiceImpl authService;

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void currentUser_shouldReturnOnlySafeCurrentAccountFields(SystemRole role) {
        AppUser user = enabledUser(role);
        when(userMapper.selectById(7L)).thenReturn(user);

        var result = authService.getCurrentUser(7L);

        assertEquals(new CurrentUserResponse(7L, "current@example.com", "张三", "/avatars/7.png", role), result);
        assertFalse(result.toString().contains("TEST-HASH-MUST-NOT-LEAK"));
        verify(userMapper).selectById(7L);
        verifyNoMoreInteractions(userMapper);
        verifyNoInteractions(passwordEncoder, jwtTokenIssuer);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void currentUser_shouldRejectInvalidIdentityBeforeQuery(Long userId) {
        BusinessException error = assertThrows(BusinessException.class, () -> authService.getCurrentUser(userId));

        assertEquals(ErrorCode.UNAUTHORIZED, error.getErrorCode());
        verifyNoInteractions(userMapper, passwordEncoder, jwtTokenIssuer);
    }

    @Test
    void currentUser_shouldRejectAccountThatNoLongerExists() {
        when(userMapper.selectById(7L)).thenReturn(null);

        BusinessException error = assertThrows(BusinessException.class, () -> authService.getCurrentUser(7L));

        assertEquals(ErrorCode.UNAUTHORIZED, error.getErrorCode());
        verifyNoInteractions(passwordEncoder, jwtTokenIssuer);
    }

    @Test
    void currentUser_shouldRejectDisabledAccount() {
        AppUser user = enabledUser(SystemRole.USER);
        user.setStatus(AppUserStatus.DISABLED);
        when(userMapper.selectById(7L)).thenReturn(user);

        BusinessException error = assertThrows(BusinessException.class, () -> authService.getCurrentUser(7L));

        assertEquals(ErrorCode.FORBIDDEN, error.getErrorCode());
        verifyNoInteractions(passwordEncoder, jwtTokenIssuer);
    }

    @Test
    void currentUser_shouldAllowMissingAvatar() {
        AppUser user = enabledUser(SystemRole.USER);
        user.setAvatarUrl(null);
        when(userMapper.selectById(7L)).thenReturn(user);

        assertNull(authService.getCurrentUser(7L).avatarUrl());
        verifyNoInteractions(passwordEncoder, jwtTokenIssuer);
    }

    private AppUser enabledUser(SystemRole role) {
        AppUser user = new AppUser();
        user.setId(7L);
        user.setEmail("current@example.com");
        user.setDisplayName("张三");
        user.setAvatarUrl("/avatars/7.png");
        user.setPasswordHash("TEST-HASH-MUST-NOT-LEAK");
        user.setStatus(AppUserStatus.ENABLED);
        user.setSystemRole(role);
        return user;
    }
}
