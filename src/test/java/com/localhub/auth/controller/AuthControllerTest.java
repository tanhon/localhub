package com.localhub.auth.controller;

import com.localhub.auth.config.RefreshTokenCookieSupport;
import com.localhub.auth.service.RefreshTokenService;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.service.AuthService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 验证正式登录接口的响应、缓存头、参数校验和异常转换
 */
@WebMvcTest(AuthController.class)
class AuthControllerTest {
    private static final String PATH = "/api/auth/login";
    private static final String EMAIL = "auth-mvc@example.com";
    private static final String PASSWORD = "  Keep-My-Spaces!21  ";
    private static final String VALID_REQUEST = """
            {"email":"auth-mvc@example.com","password":"  Keep-My-Spaces!21  "}
            """;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private TokenRevocationService tokenRevocationService;

    @MockitoBean
    private RefreshTokenService refreshTokenService;

    @MockitoBean
    private RefreshTokenCookieSupport refreshTokenCookieSupport;

    @BeforeEach
    void setUpOriginDefaults() {
        when(refreshTokenCookieSupport.classifyLoginOrigin(null))
                .thenReturn(RefreshTokenCookieSupport.LoginOriginDecision.ABSENT);
    }

    @Test
    void login_shouldReturnTokenWithNoStoreAndPreserveRawPassword() throws Exception {
        LoginResponse response = new LoginResponse(
                "test-header.test-payload.test-signature", "Bearer",
                Instant.parse("2026-10-27T08:15:00Z"), 7L, "登录测试用户");
        when(authService.login(EMAIL, PASSWORD)).thenReturn(response);

        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.data", aMapWithSize(5)))
                .andExpect(jsonPath("$.data.accessToken").value(response.accessToken()))
                .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.data.expiresAt").value("2026-10-27T08:15:00Z"))
                .andExpect(jsonPath("$.data.userId").value(7))
                .andExpect(jsonPath("$.data.displayName").value("登录测试用户"))
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.email").doesNotExist())
                .andExpect(content().string(not(containsString("TEST-HASH-MUST-NOT-LEAK"))))
                .andExpect(content().string(not(containsString(PASSWORD))));

        verify(authService).login(EMAIL, PASSWORD);
        verifyNoMoreInteractions(authService);
    }

    @Test
    void login_shouldHideSigningFailureAndNeverReturnSuccessfulToken() throws Exception {
        when(authService.login(EMAIL, PASSWORD))
                .thenThrow(new JwtEncodingException("TEST_SIGNING_INTERNAL_DETAIL"));

        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("服务器内部错误"))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(content().string(not(containsString("TEST_SIGNING_INTERNAL_DETAIL"))));
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void login_shouldRejectInvalidDtoBeforeCallingService(String request) throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").isEmpty());

        verifyNoInteractions(authService);
    }

    static Stream<String> invalidRequests() {
        return Stream.of(
                "{}",
                "{\"password\":\"LocalHub!21\"}",
                "{\"email\":null,\"password\":\"LocalHub!21\"}",
                "{\"email\":\"\",\"password\":\"LocalHub!21\"}",
                "{\"email\":\"not-an-email\",\"password\":\"LocalHub!21\"}",
                "{\"email\":\"auth-mvc@example.com\"}",
                "{\"email\":\"auth-mvc@example.com\",\"password\":null}",
                "{\"email\":\"auth-mvc@example.com\",\"password\":\"\"}",
                "{\"email\":\"auth-mvc@example.com\",\"password\":\"   \"}",
                "{\"email\":\"" + "a".repeat(256) + "@example.com\",\"password\":\"LocalHub!21\"}"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null"})
    void login_shouldReturnBadRequestForMissingOrUnreadableBody(String body) throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").isEmpty());

        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"BAD_REQUEST", "UNAUTHORIZED", "FORBIDDEN"})
    void login_shouldUseBusinessHttpStatusAndUnifiedResponse(ErrorCode code) throws Exception {
        when(authService.login(EMAIL, PASSWORD))
                .thenThrow(new BusinessException(code, "TEST_BUSINESS_MESSAGE"));

        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().is(code.getCode()))
                .andExpect(jsonPath("$.code").value(code.getCode()))
                .andExpect(jsonPath("$.message").value("TEST_BUSINESS_MESSAGE"))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void login_shouldHideUnexpectedErrorDetails() throws Exception {
        when(authService.login(EMAIL, PASSWORD))
                .thenThrow(new IllegalStateException("TEST_AUTH_INTERNAL_DETAIL"));

        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("服务器内部错误"))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(content().string(not(containsString("TEST_AUTH_INTERNAL_DETAIL"))));
    }
}
