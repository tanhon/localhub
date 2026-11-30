package com.localhub.auth.controller;

import com.localhub.auth.config.RefreshTokenCookieSupport;
import com.localhub.auth.dto.IssuedRefreshSession;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.RefreshOutcome;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.support.JwtMvcTestSupport;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通过真实 Security 过滤链验证浏览器 Refresh Cookie 登录、刷新轮换、防 CSRF Origin 与 Cookie 登出。
 */
@WebMvcTest(AuthController.class)
@TestPropertySource(properties = {
        "localhub.auth.refresh.allowed-origins=http://127.0.0.1:8080,http://localhost:8080",
        "localhub.auth.refresh.cookie-secure=true"
})
class RefreshTokenControllerTest extends JwtMvcTestSupport {

    private static final String ALLOWED_ORIGIN = "http://127.0.0.1:8080";
    private static final String LOGIN_BODY = """
            {"email":"browser@example.com","password":"ValidPassword!21"}
            """;

    @Autowired
    private Clock clock;

    @MockitoBean
    private AuthService authService;

    @Test
    void loginWithAllowedOrigin_shouldIssueHttpOnlyStrictRefreshCookieAndLoginResponse() throws Exception {
        LoginResponse loginResponse = new LoginResponse(
                "jwt-access-token", "Bearer", clock.instant().plusSeconds(900), 7L, "浏览器用户"
        );
        when(refreshTokenService.loginWithRefresh("browser@example.com", "ValidPassword!21"))
                .thenReturn(new IssuedRefreshSession(loginResponse, "raw-refresh-1", Duration.ofDays(14)));

        mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN_BODY))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, allOf(
                        containsString(RefreshTokenCookieSupport.COOKIE_NAME + "=raw-refresh-1"),
                        containsString("Path=/api/auth/refresh"),
                        containsString("HttpOnly"),
                        containsString("Secure"),
                        containsString("SameSite=Strict"),
                        containsString("Max-Age=1209600")
                )))
                .andExpect(jsonPath("$.data.accessToken").value("jwt-access-token"))
                .andExpect(jsonPath("$.data.userId").value(7));

        verify(refreshTokenService).loginWithRefresh("browser@example.com", "ValidPassword!21");
        verifyNoInteractions(authService);
    }

    @Test
    void loginWithoutOrigin_shouldStayBearerOnlyWithoutSettingCookie() throws Exception {
        LoginResponse loginResponse = new LoginResponse(
                "jwt-access-token", "Bearer", clock.instant().plusSeconds(900), 7L, "接口用户"
        );
        when(authService.login("browser@example.com", "ValidPassword!21")).thenReturn(loginResponse);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN_BODY))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.data.accessToken").value("jwt-access-token"));

        verify(authService).login("browser@example.com", "ValidPassword!21");
        verifyNoInteractions(refreshTokenService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example", "null"})
    void loginWithDisallowedOrigin_shouldReturn403WithoutCookieOrServiceCall(String origin) throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, origin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(LOGIN_BODY))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.code").value(403));

        verifyNoInteractions(authService, refreshTokenService);
    }

    @Test
    void refresh_shouldBypassExpiredBearerFilterRotateCookieAndReturnAccessToken() throws Exception {
        LoginResponse nextLogin = new LoginResponse(
                "new-jwt-token", "Bearer", clock.instant().plusSeconds(900), 7L, "浏览器用户"
        );
        when(refreshTokenService.refresh("raw-refresh-1"))
                .thenReturn(RefreshOutcome.rotated(new IssuedRefreshSession(
                        nextLogin, "raw-refresh-2", Duration.ofDays(10)
                )));

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredBearer())
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "raw-refresh-1")))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, allOf(
                        containsString(RefreshTokenCookieSupport.COOKIE_NAME + "=raw-refresh-2"),
                        containsString("Path=/api/auth/refresh"),
                        containsString("HttpOnly"),
                        containsString("SameSite=Strict"),
                        containsString("Max-Age=864000")
                )))
                .andExpect(jsonPath("$.data.accessToken").value("new-jwt-token"));

        verify(refreshTokenService).refresh("raw-refresh-1");
        verifyNoInteractions(tokenRevocationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INVALID", "REUSED"})
    void refresh_shouldReturn401AndClearCookieWhenInvalidOrReused(String outcomeType) throws Exception {
        RefreshOutcome outcome = outcomeType.equals("REUSED")
                ? RefreshOutcome.reused()
                : RefreshOutcome.invalid();
        when(refreshTokenService.refresh("bad-token")).thenReturn(outcome);

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "bad-token")))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, allOf(
                        containsString(RefreshTokenCookieSupport.COOKIE_NAME + "="),
                        containsString("Path=/api/auth/refresh"),
                        containsString("Max-Age=0")
                )))
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void refresh_shouldReturn503AndKeepCookieWhenDatabaseFails() throws Exception {
        when(refreshTokenService.refresh("valid-token"))
                .thenThrow(new DataAccessResourceFailureException("TEST_DB_DOWN"));

        mockMvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "valid-token")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.code").value(503));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/refresh", "/api/auth/refresh/logout"})
    void refreshEndpoints_shouldRejectMissingOrUntrustedOriginWith403AndKeepCookie(String path) throws Exception {
        mockMvc.perform(post(path).cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "tok")))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.code").value(403));

        mockMvc.perform(post(path)
                        .header(HttpHeaders.ORIGIN, "https://evil.example")
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "tok")))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.code").value(403));

        verifyNoInteractions(refreshTokenService);
    }

    @Test
    void refreshLogout_shouldBypassExpiredBearerRevokeAndClearCookie() throws Exception {
        mockMvc.perform(post("/api/auth/refresh/logout")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredBearer())
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "raw-refresh-1")))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, allOf(
                        containsString(RefreshTokenCookieSupport.COOKIE_NAME + "="),
                        containsString("Path=/api/auth/refresh"),
                        containsString("Max-Age=0")
                )))
                .andExpect(jsonPath("$.code").value(200));

        verify(refreshTokenService).revokeByToken("raw-refresh-1");
        verifyNoInteractions(tokenRevocationService);
    }

    @Test
    void refreshLogout_shouldReturn503AndKeepCookieWhenDatabaseFails() throws Exception {
        doThrow(new DataAccessResourceFailureException("TEST_DB_DOWN"))
                .when(refreshTokenService).revokeByToken("raw-refresh-1");

        mockMvc.perform(post("/api/auth/refresh/logout")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(new Cookie(RefreshTokenCookieSupport.COOKIE_NAME, "raw-refresh-1")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.code").value(503));
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/auth/refresh", "GET,/api/auth/refresh/logout", "POST,/api/auth/refresh/extra"})
    void unlistedRefreshRoutes_shouldRemainDenied(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(refreshTokenService);
    }

    private String expiredBearer() {
        var claims = JwtClaimsSet.builder()
                .issuer("localhub")
                .subject("7")
                .audience(List.of("localhub-api"))
                .id(UUID.randomUUID().toString())
                .claim("auth_version", "0")
                .claim("roles", List.of("USER"))
                .issuedAt(clock.instant().minusSeconds(1200))
                .expiresAt(clock.instant().minusSeconds(60))
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(claims)).getTokenValue();
    }
}
