package com.localhub.auth.service.impl;

import com.localhub.user.domain.SystemRole;

import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtEncodingException;

import java.time.Instant;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 只验证登录对凭据核验与签发组件的组合，不重复测试BCrypt和JWT算法
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceLoginTest {

    private static final String EMAIL = "login-unit@example.com";
    private static final String PASSWORD = "  Keep-My-Spaces!21  ";
    private static final String HASH = "TEST-STORED-HASH";

    @Mock
    private AppUserMapper appUserMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtTokenIssuer jwtTokenIssuer;

    @InjectMocks
    private AuthServiceImpl authService;

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void login_shouldVerifyPasswordBeforeIssuingTokenForDatabaseUser(SystemRole role) {
        when(appUserMapper.selectOne(any())).thenReturn(user(AppUserStatus.ENABLED, role));
        when(passwordEncoder.matches(PASSWORD, HASH)).thenReturn(true);
        Instant issuedAt = Instant.parse("2026-10-27T08:00:00Z");
        Instant expiresAt = issuedAt.plusSeconds(900);
        Jwt jwt = Jwt.withTokenValue("test-header.test-payload.test-signature")
                .header("alg", "HS256").subject("7")
                .issuedAt(issuedAt).expiresAt(expiresAt).build();
        when(jwtTokenIssuer.issueAccessToken(7L, role, 0L)).thenReturn(jwt);

        LoginResponse response = authService.login(EMAIL, PASSWORD);

        assertAll(
                () -> assertEquals(jwt.getTokenValue(), response.accessToken()),
                () -> assertEquals("Bearer", response.tokenType()),
                () -> assertEquals(jwt.getExpiresAt(), response.expiresAt()),
                () -> assertEquals(7L, response.userId()),
                () -> assertEquals("登录测试用户", response.displayName())
        );
        var calls = inOrder(appUserMapper, passwordEncoder, jwtTokenIssuer);
        calls.verify(appUserMapper).selectOne(any());
        calls.verify(passwordEncoder).matches(PASSWORD, HASH);
        calls.verify(jwtTokenIssuer).issueAccessToken(7L, role, 0L);
        verifyNoMoreInteractions(appUserMapper, passwordEncoder, jwtTokenIssuer);
    }

    @ParameterizedTest
    @MethodSource("rejectedCredentials")
    void login_shouldNeverIssueTokenWhenCredentialsAreRejected(
            AppUserStatus status, boolean passwordMatches, ErrorCode expectedCode) {
        when(appUserMapper.selectOne(any())).thenReturn(status == null ? null : user(status));
        if (status != null) {
            when(passwordEncoder.matches(PASSWORD, HASH)).thenReturn(passwordMatches);
        }

        BusinessException failure = assertThrows(BusinessException.class,
                () -> authService.login(EMAIL, PASSWORD));

        assertEquals(expectedCode, failure.getErrorCode());
        verifyNoInteractions(jwtTokenIssuer);
    }

    static Stream<Arguments> rejectedCredentials() {
        return Stream.of(
                Arguments.of(null, false, ErrorCode.UNAUTHORIZED),
                Arguments.of(AppUserStatus.ENABLED, false, ErrorCode.UNAUTHORIZED),
                Arguments.of(AppUserStatus.DISABLED, true, ErrorCode.FORBIDDEN)
        );
    }

    @Test
    void login_shouldPropagateSigningFailureInsteadOfReturningSuccess() {
        when(appUserMapper.selectOne(any())).thenReturn(user(AppUserStatus.ENABLED));
        when(passwordEncoder.matches(PASSWORD, HASH)).thenReturn(true);
        JwtEncodingException failure = new JwtEncodingException("TEST_SIGNING_FAILURE");
        when(jwtTokenIssuer.issueAccessToken(7L, SystemRole.USER, 0L)).thenThrow(failure);

        assertSame(failure, assertThrows(JwtEncodingException.class,
                () -> authService.login(EMAIL, PASSWORD)));
        verify(jwtTokenIssuer).issueAccessToken(7L, SystemRole.USER, 0L);
        verifyNoMoreInteractions(jwtTokenIssuer);
    }

    private AppUser user(AppUserStatus status) {
        return user(status, SystemRole.USER);
    }

    private AppUser user(AppUserStatus status, SystemRole role) {
        AppUser user = new AppUser();
        user.setId(7L);
        user.setEmail(EMAIL);
        user.setDisplayName("登录测试用户");
        user.setPasswordHash(HASH);
        user.setStatus(status);
        user.setSystemRole(role);
        return user;
    }
}
