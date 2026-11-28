package com.localhub.auth.service.impl;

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
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 验证凭据核验的分支和调用顺序，真实SQL与BCrypt由集成测试覆盖
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceImplTest {
    private static final String EMAIL = "auth-unit@example.com";
    private static final String PASSWORD = "  Keep-My-Spaces!21  ";
    private static final String STORED_HASH = "TEST-STORED-HASH";

    @Mock
    private AppUserMapper userMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @InjectMocks
    private AuthServiceImpl authService;

    @ParameterizedTest
    @MethodSource("invalidEmails")
    void verifyCredentials_shouldRejectInvalidEmailBeforeDatabaseAccess(String email) {
        assertBusinessError(ErrorCode.BAD_REQUEST,
                () -> authService.verifyCredentials(email, PASSWORD));

        verifyNoInteractions(userMapper, passwordEncoder);
    }

    static Stream<String> invalidEmails() {
        return Stream.of(null, "", "   ", "a".repeat(256));
    }

    @ParameterizedTest
    @MethodSource("invalidPasswords")
    void verifyCredentials_shouldRejectInvalidPasswordBeforeDatabaseAccess(String password) {
        assertBusinessError(ErrorCode.BAD_REQUEST,
                () -> authService.verifyCredentials(EMAIL, password));

        verifyNoInteractions(userMapper, passwordEncoder);
    }

    static Stream<String> invalidPasswords() {
        return Stream.of(null, "", "\t\n", "中".repeat(25));
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void verifyCredentials_shouldReturnVerifiedUserWithoutChangingPassword(SystemRole role) {
        AppUser user = user(AppUserStatus.ENABLED);
        user.setSystemRole(role);
        when(userMapper.selectOne(any())).thenReturn(user);
        when(passwordEncoder.matches(PASSWORD, STORED_HASH)).thenReturn(true);

        assertSame(user, authService.verifyCredentials(EMAIL, PASSWORD));

        verify(userMapper).selectOne(any());
        verify(passwordEncoder).matches(PASSWORD, STORED_HASH);
        verifyNoMoreInteractions(userMapper, passwordEncoder);
    }

    @Test
    void verifyCredentials_shouldNotCheckPasswordWhenUserIsMissing() {
        BusinessException exception = assertBusinessError(ErrorCode.UNAUTHORIZED,
                () -> authService.verifyCredentials(EMAIL, PASSWORD));

        assertEquals("邮箱或密码错误", exception.getMessage());
        verify(userMapper).selectOne(any());
        verifyNoInteractions(passwordEncoder);
    }

    @Test
    void verifyCredentials_shouldUseGenericMessageForWrongPassword() {
        when(userMapper.selectOne(any())).thenReturn(user(AppUserStatus.ENABLED));
        when(passwordEncoder.matches(PASSWORD, STORED_HASH)).thenReturn(false);

        BusinessException exception = assertBusinessError(ErrorCode.UNAUTHORIZED,
                () -> authService.verifyCredentials(EMAIL, PASSWORD));

        assertEquals("邮箱或密码错误", exception.getMessage());
        verifyNoMoreInteractionsAfterLookupAndMatch();
    }

    @Test
    void verifyCredentials_shouldRejectDisabledUserAfterPasswordMatches() {
        when(userMapper.selectOne(any())).thenReturn(user(AppUserStatus.DISABLED));
        when(passwordEncoder.matches(PASSWORD, STORED_HASH)).thenReturn(true);

        BusinessException exception = assertBusinessError(ErrorCode.FORBIDDEN,
                () -> authService.verifyCredentials(EMAIL, PASSWORD));

        assertEquals("当前账号不可用", exception.getMessage());
        verifyNoMoreInteractionsAfterLookupAndMatch();
    }

    @Test
    void verifyCredentials_shouldNotRevealDisabledStatusForWrongPassword() {
        when(userMapper.selectOne(any())).thenReturn(user(AppUserStatus.DISABLED));
        when(passwordEncoder.matches(PASSWORD, STORED_HASH)).thenReturn(false);

        BusinessException exception = assertBusinessError(ErrorCode.UNAUTHORIZED,
                () -> authService.verifyCredentials(EMAIL, PASSWORD));

        assertEquals("邮箱或密码错误", exception.getMessage());
    }

    @Test
    void verifyCredentials_shouldNotDisguiseDatabaseFailureAsWrongPassword() {
        var failure = new DataAccessResourceFailureException("TEST_DATABASE_FAILURE");
        when(userMapper.selectOne(any())).thenThrow(failure);

        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> authService.verifyCredentials(EMAIL, PASSWORD)));
        verifyNoInteractions(passwordEncoder);
    }

    private AppUser user(AppUserStatus status) {
        AppUser user = new AppUser();
        user.setId(7L);
        user.setEmail(EMAIL);
        user.setPasswordHash(STORED_HASH);
        user.setStatus(status);
        return user;
    }

    private BusinessException assertBusinessError(ErrorCode code, Runnable action) {
        BusinessException exception = assertThrows(BusinessException.class, action::run);
        assertEquals(code, exception.getErrorCode());
        return exception;
    }

    private void verifyNoMoreInteractionsAfterLookupAndMatch() {
        verify(userMapper).selectOne(any());
        verify(passwordEncoder).matches(PASSWORD, STORED_HASH);
        verifyNoMoreInteractions(userMapper, passwordEncoder);
    }
}
