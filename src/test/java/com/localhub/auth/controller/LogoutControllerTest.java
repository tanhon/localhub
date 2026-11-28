package com.localhub.auth.controller;

import com.localhub.auth.service.AuthService;
import com.localhub.auth.support.JwtMvcTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 通过真实JWT过滤链验证登出及故障响应，不读取私有配置或打印令牌 */
@WebMvcTest(AuthController.class)
class LogoutControllerTest extends JwtMvcTestSupport {
    private static final String PATH = "/api/auth/logout";
    private static final String JTI = "c13a4bb0-95fa-4086-85b9-548573559102";
    @Autowired private Clock clock;
    @MockitoBean private AuthService authService;

    @ParameterizedTest
    @ValueSource(strings = {"USER", "ADMIN"})
    void logout_shouldUseOnlyVerifiedClaimsAndReturnNoStoreWithoutSession(String role) throws Exception {
        String token = sign(claims().claim("roles", List.of(role)));
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("X-User-Id", "99").param("userId", "99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":99,\"jti\":\"untrusted\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));
        verify(tokenRevocationService).isRevoked(JTI);
        verify(tokenRevocationService).revoke(JTI, 7L, clock.instant().plusSeconds(900));
        verifyNoInteractions(authService);
    }

    @Test
    void missingToken_shouldRejectWithoutCallingServices() throws Exception {
        mockMvc.perform(post(PATH).header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        verifyNoInteractions(tokenRevocationService, authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-id", "expired", "malformed-token"})
    void invalidToken_shouldRejectBeforeRevocationLookup(String scenario) throws Exception {
        var claims = claims();
        if (scenario.equals("missing-id")) claims.claims(map -> map.remove("jti"));
        if (scenario.equals("expired")) claims.expiresAt(clock.instant().minusSeconds(1));
        String token = scenario.equals("malformed-token") ? "not-a-jwt" : sign(claims);
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(tokenRevocationService, authService);
    }

    @Test
    void malformedId_shouldMapServiceValidationFailureTo401() throws Exception {
        when(tokenRevocationService.isRevoked("bad-id")).thenThrow(new IllegalArgumentException("TEST_INVALID_ID"));
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims().id("bad-id"))))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verify(tokenRevocationService).isRevoked("bad-id");
        verifyNoMoreInteractions(tokenRevocationService);
    }

    @Test
    void revokedToken_shouldRejectBeforeController() throws Exception {
        when(tokenRevocationService.isRevoked(JTI)).thenReturn(true);
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verify(tokenRevocationService).isRevoked(JTI);
        verifyNoMoreInteractions(tokenRevocationService);
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/logout", "/api/auth/me", "/api/admin/activities"})
    void revocationLookupFailure_shouldReturn503EvenInsideBearerFilter(String path) throws Exception {
        when(tokenRevocationService.isRevoked(JTI))
                .thenThrow(new DataAccessResourceFailureException("TEST_REDIS_UNAVAILABLE"));
        var request = path.equals(PATH) ? post(path) : get(path);
        mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
        verify(tokenRevocationService).isRevoked(JTI);
        verifyNoMoreInteractions(tokenRevocationService);
        verifyNoInteractions(authService);
    }

    @Test
    void accountVersionLookupFailureReturns503BeforeBusinessCode() throws Exception {
        when(accountVersions.selectEnabledAuthVersion(7L))
                .thenThrow(new DataAccessResourceFailureException("TEST_MYSQL_UNAVAILABLE"));
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(503));
        verifyNoInteractions(authService);
    }

    @Test
    void revocationWriteFailure_shouldReturn503InsteadOfFalseSuccess() throws Exception {
        doThrow(new DataAccessResourceFailureException("TEST_REDIS_UNAVAILABLE"))
                .when(tokenRevocationService).revoke(JTI, 7L, clock.instant().plusSeconds(900));
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "DELETE"})
    void wrongHttpMethod_shouldNotRevokeToken(String method) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isForbidden());
        verify(tokenRevocationService).isRevoked(JTI);
        verifyNoMoreInteractions(tokenRevocationService);
    }

    @Test
    void logoutExtraPath_shouldRemainDenied() throws Exception {
        mockMvc.perform(post(PATH + "/extra").header(HttpHeaders.AUTHORIZATION, "Bearer " + sign(claims())))
                .andExpect(status().isForbidden());
        verify(tokenRevocationService).isRevoked(JTI);
        verifyNoMoreInteractions(tokenRevocationService);
    }

    private JwtClaimsSet.Builder claims() {
        return JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("7").audience(List.of("localhub-api"))
                .id(JTI).issuedAt(clock.instant().minusSeconds(60)).expiresAt(clock.instant().plusSeconds(900))
                .claim("roles", List.of("USER"));
    }

    private String sign(JwtClaimsSet.Builder claims) {
        return jwtEncoder.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
    }
}
