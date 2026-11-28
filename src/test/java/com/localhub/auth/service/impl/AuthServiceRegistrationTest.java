package com.localhub.auth.service.impl;

import com.localhub.auth.dto.RegisterRequest;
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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 验证注册业务、有限重试及MySQL异常分类，不连接数据库 */
@ExtendWith(MockitoExtension.class)
class AuthServiceRegistrationTest {
    private static final String PASSWORD = "Example-Password2026!";
    private static final String HASH = "test-hash-not-a-real-credential";
    @Mock private AppUserMapper userMapper;
    @Mock private PasswordEncoder encoder;
    @Mock private JwtTokenIssuer issuer;
    @InjectMocks private AuthServiceImpl service;

    @Test
    void register_shouldInsertOrdinaryAccountAndReturnOnlySafeProfile() {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        when(userMapper.insert(any(AppUser.class))).thenAnswer(call -> {
            AppUser user = call.getArgument(0);
            assertNull(user.getId());
            assertEquals("register@example.com", user.getEmail());
            assertEquals(HASH, user.getPasswordHash());
            assertEquals(SystemRole.USER, user.getSystemRole());
            assertEquals(AppUserStatus.ENABLED, user.getStatus());
            assertTrue(user.getDisplayName().matches("user_[a-f0-9]{32}"));
            assertNull(user.getAvatarUrl());
            user.setId(7L);
            return 1;
        });

        var response = service.register(request());
        assertEquals(7L, response.id());
        assertEquals(SystemRole.USER, response.systemRole());
        assertFalse(response.toString().contains(PASSWORD));
        assertFalse(response.toString().contains(HASH));
        verify(encoder).encode(PASSWORD);
        verify(userMapper).insert(any(AppUser.class));
        verifyNoMoreInteractions(userMapper);
        verifyNoInteractions(issuer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"uk_app_user_email", "app_user.uk_app_user_email"})
    void register_shouldTranslateEmailConflictWithoutRetry(String key) {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        var duplicate = duplicate(key);
        when(userMapper.insert(any(AppUser.class))).thenThrow(duplicate);
        var error = assertThrows(BusinessException.class, () -> service.register(request()));
        assertEquals(ErrorCode.CONFLICT, error.getErrorCode());
        assertEquals("该邮箱已注册", error.getMessage());
        assertSame(duplicate, error.getCause());
        verify(userMapper).insert(any(AppUser.class));
        verifyNoInteractions(issuer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"uk_app_user_display_name", "app_user.uk_app_user_display_name"})
    void register_shouldRetryNicknameWithFreshEntityAndHashOnlyOnce(String key) {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        List<AppUser> attempts = new ArrayList<>();
        when(userMapper.insert(any(AppUser.class))).thenAnswer(call -> {
            AppUser user = call.getArgument(0);
            attempts.add(user);
            if (attempts.size() == 1) {
                user.setId(99L);
                throw duplicate(key);
            }
            assertNull(user.getId());
            user.setId(8L);
            return 1;
        });
        assertEquals(8L, service.register(request()).id());
        assertEquals(2, attempts.size());
        assertNotSame(attempts.get(0), attempts.get(1));
        assertNotEquals(attempts.get(0).getDisplayName(), attempts.get(1).getDisplayName());
        assertEquals(attempts.get(0).getPasswordHash(), attempts.get(1).getPasswordHash());
        verify(encoder).encode(PASSWORD);
        verifyNoInteractions(issuer);
    }

    @Test
    void register_shouldStopAfterThreeNicknameAttempts() {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        when(userMapper.insert(any(AppUser.class))).thenThrow(duplicate("app_user.uk_app_user_display_name"));
        var error = assertThrows(BusinessException.class, () -> service.register(request()));
        assertEquals(ErrorCode.INTERNAL_SERVER_ERROR, error.getErrorCode());
        verify(userMapper, times(3)).insert(any(AppUser.class));
        verify(encoder).encode(PASSWORD);
        verifyNoInteractions(issuer);
    }

    @ParameterizedTest
    @MethodSource("unrecognizedDuplicates")
    void register_shouldNotRetryUnrecognizedConstraintOrErrorCode(DuplicateKeyException duplicate) {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        when(userMapper.insert(any(AppUser.class))).thenThrow(duplicate);
        assertSame(duplicate, assertThrows(DuplicateKeyException.class, () -> service.register(request())));
        verify(userMapper).insert(any(AppUser.class));
    }

    static Stream<DuplicateKeyException> unrecognizedDuplicates() {
        return Stream.of(duplicate("app_user.PRIMARY"),
                new DuplicateKeyException("wrapper without SQL cause"),
                new DuplicateKeyException("wrapper", new SQLException(null, "23000", 1062)),
                new DuplicateKeyException("wrapper", new SQLException("for key 'uk_app_user_email'", "23000", 999)),
                new DuplicateKeyException("wrapper", new SQLException(
                        "Duplicate entry 'uk_app_user_email' for key 'another_key'", "23000", 1062)));
    }

    @Test
    void register_shouldPropagateConnectionFailureWithoutRetry() {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        var failure = new DataAccessResourceFailureException("test connection failure");
        when(userMapper.insert(any(AppUser.class))).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () -> service.register(request())));
        verify(userMapper).insert(any(AppUser.class));
    }

    @Test
    void register_shouldRejectZeroAffectedRows() {
        when(encoder.encode(PASSWORD)).thenReturn(HASH);
        when(userMapper.insert(any(AppUser.class))).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.register(request()));
        verify(userMapper).insert(any(AppUser.class));
    }

    @Test
    void register_shouldRejectInvalidPasswordBeforeEncodingOrInserting() {
        var error = assertThrows(BusinessException.class,
                () -> service.register(new RegisterRequest("register@example.com", "short", "short")));
        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
        verifyNoInteractions(encoder, userMapper, issuer);
    }

    private RegisterRequest request() {
        return new RegisterRequest("register@example.com", PASSWORD, PASSWORD);
    }

    private static DuplicateKeyException duplicate(String key) {
        return new DuplicateKeyException("test duplicate wrapper",
                new SQLException("Duplicate entry 'test' for key '" + key + "'", "23000", 1062));
    }
}
