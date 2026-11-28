package com.localhub.auth.controller;

import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Clock;
import java.util.List;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实签名、验签和访问规则验证当前用户接口，不连接数据库 */
@WebMvcTest(AuthController.class)
class CurrentUserControllerTest extends JwtMvcTestSupport {
    private static final String PATH = "/api/auth/me";
    @MockitoBean private AuthService authService;
    @Autowired private Clock clock;

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void currentUser_shouldUseJwtIdentityAndReturnSafeNoStoreResponse(SystemRole role) throws Exception {
        when(authService.getCurrentUser(7L)).thenReturn(profile(role));

        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, List.of(role.name())))
                        .header("X-User-Id", "999").param("userId", "888"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.data", aMapWithSize(5)))
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.email").value("current@example.com"))
                .andExpect(jsonPath("$.data.displayName").value("张三"))
                .andExpect(jsonPath("$.data.avatarUrl").value("/avatars/7.png"))
                .andExpect(jsonPath("$.data.systemRole").value(role.name()))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andExpect(jsonPath("$.data.accessToken").doesNotExist())
                .andExpect(jsonPath("$.data.status").doesNotExist())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));
        verify(authService).getCurrentUser(7L);
        verifyNoMoreInteractions(authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc", "9223372036854775808"})
    void currentUser_shouldIgnoreMalformedLegacyHeader(String header) throws Exception {
        when(authService.getCurrentUser(7L)).thenReturn(profile(SystemRole.USER));
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, List.of("USER")))
                        .header("X-User-Id", header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(7));
        verify(authService).getCurrentUser(7L);
    }

    @Test
    void currentUser_shouldRequireBearerInsteadOfClientIdentity() throws Exception {
        mockMvc.perform(get(PATH).header("X-User-Id", "7").param("userId", "7"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(authService);
    }

    @Test
    void currentUser_shouldRejectExpiredTokenBeforeCallingService() throws Exception {
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("7").audience(List.of("localhub-api"))
                .issuedAt(clock.instant().minusSeconds(900)).expiresAt(clock.instant().minusSeconds(1)).build();
        String expired = jwtEncoder.encode(JwtEncoderParameters.from(claims)).getTokenValue();
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + expired))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(authService);
    }

    @Test
    void currentUser_shouldAllowAuthenticatedLegacyTokenWithoutRoles() throws Exception {
        when(authService.getCurrentUser(7L)).thenReturn(profile(SystemRole.USER));
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, null)))
                .andExpect(status().isOk());
        verify(authService).getCurrentUser(7L);
    }

    @ParameterizedTest
    @CsvSource({"UNAUTHORIZED,401", "FORBIDDEN,403"})
    void currentUser_shouldReturnUnifiedAccountErrors(ErrorCode code, int status) throws Exception {
        when(authService.getCurrentUser(1L)).thenThrow(new BusinessException(code));
        mockMvc.perform(authenticatedGet(PATH)).andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(status)).andExpect(jsonPath("$.data").isEmpty());
        verify(authService).getCurrentUser(1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void currentUser_shouldNotOpenOtherHttpMethods(String method) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, List.of("USER"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/auth/me/extra", "GET,/api/auth/logout"})
    void currentUser_shouldNotOpenUnimplementedAuthPaths(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, List.of("USER"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(authService);
    }

    private CurrentUserResponse profile(SystemRole role) {
        return new CurrentUserResponse(7L, "current@example.com", "张三", "/avatars/7.png", role);
    }
}
