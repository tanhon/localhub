package com.localhub.auth.controller;

import java.util.List;
import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.dto.RegisterRequest;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 用真实JWT过滤链验证准确的匿名注册入口，Service独立模拟 */
@WebMvcTest(AuthController.class)
class RegistrationControllerTest extends JwtMvcTestSupport {
    private static final String PATH = "/api/auth/register";
    private static final String PASSWORD = "Example-Password2026!";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @MockitoBean private AuthService authService;

    @Test
    void register_shouldAllowAnonymousAndIgnoreClientIdentityAndRole() throws Exception {
        var input = validBody();
        input.put("email", " user.name+test@example.com ");
        input.put("systemRole", "ADMIN");
        input.put("roles", new String[]{"ADMIN"});
        input.put("status", "DISABLED");
        input.put("id", 999L);
        input.put("displayName", "不能采用客户端昵称");
        var expected = new RegisterRequest("user.name+test@example.com", PASSWORD, PASSWORD);
        when(authService.register(expected)).thenReturn(
                new CurrentUserResponse(7L, expected.email(), "user_test", null, SystemRole.USER));

        var result = mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Id", "999").param("userId", "888")
                        .content(JSON.writeValueAsString(input)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.data", aMapWithSize(5)))
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.email").value(expected.email()))
                .andExpect(jsonPath("$.data.systemRole").value("USER"))
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andExpect(jsonPath("$.data.confirmPassword").doesNotExist())
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.accessToken").doesNotExist())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(response -> assertNull(response.getRequest().getSession(false))).andReturn();
        assertFalse(result.getResponse().getContentAsString().contains(PASSWORD));
        verify(authService).register(expected);
        verifyNoMoreInteractions(authService);
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void register_shouldValidateRequestBeforeService(Map<String, Object> input) throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(input)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(authService);
    }

    static Stream<Map<String, Object>> invalidBodies() {
        return Stream.of(bodyWith("email", null), bodyWith("email", ""), bodyWith("email", "bad-email"),
                bodyWith("email", "a".repeat(256) + "@example.com"), bodyWith("password", null),
                bodyWith("password", " "), bodyWith("confirmPassword", null), bodyWith("confirmPassword", "\t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null"})
    void register_shouldRejectMissingOrMalformedJson(String input) throws Exception {
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @CsvSource({"BAD_REQUEST,400", "CONFLICT,409", "INTERNAL_SERVER_ERROR,500"})
    void register_shouldUseUnifiedBusinessErrors(ErrorCode code, int expectedStatus) throws Exception {
        when(authService.register(any())).thenThrow(new BusinessException(code));
        mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(validBody())))
                .andExpect(status().is(expectedStatus)).andExpect(jsonPath("$.code").value(expectedStatus))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void register_shouldNotIgnoreInvalidBearerEvenOnPublicEndpoint() throws Exception {
        mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer invalid-token")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(validBody())))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "PATCH", "DELETE"})
    void register_shouldNotOpenOtherMethods(String method) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(7L, List.of("USER"))))
                .andExpect(status().isForbidden());
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/register/extra", "/api/auth/logout/extra"})
    void register_shouldNotOpenWholeAuthNamespace(String path) throws Exception {
        mockMvc.perform(authenticatedPost(path)).andExpect(status().isForbidden());
        verifyNoInteractions(authService);
    }

    @Test
    void register_shouldLeaveCurrentUserAndManagementProtected() throws Exception {
        mockMvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mockMvc.perform(authenticatedPost("/api/admin/activities")).andExpect(status().isForbidden());
        verifyNoInteractions(authService);
    }

    private static Map<String, Object> validBody() {
        return new LinkedHashMap<>(Map.of("email", "register@example.com", "password", PASSWORD, "confirmPassword", PASSWORD));
    }

    private static Map<String, Object> bodyWith(String key, Object value) {
        var body = validBody();
        body.put(key, value);
        return body;
    }
}
