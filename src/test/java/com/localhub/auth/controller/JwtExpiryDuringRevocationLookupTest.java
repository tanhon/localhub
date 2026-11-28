package com.localhub.auth.controller;

import com.localhub.auth.service.AuthService;
import com.localhub.auth.support.JwtMvcTestSupport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证撤销查询跨过到期及保留时间后，HTTP请求仍在过滤链返回401 */
@WebMvcTest(AuthController.class)
class JwtExpiryDuringRevocationLookupTest extends JwtMvcTestSupport {
    @MockitoBean private Clock clock;
    @MockitoBean private AuthService authService;

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/me", "/api/auth/logout"})
    void expiryDuringLookup_shouldRejectBeforeController(String path) throws Exception {
        // 与共享测试签发器的固定时间一致，不读取真实时钟或等待15分钟
        Instant issuedAt = Instant.parse("2026-10-28T02:00:00Z");
        AtomicReference<Instant> time = new AtomicReference<>(issuedAt);
        when(clock.instant()).thenAnswer(invocation -> time.get());
        when(tokenRevocationService.isRevoked(anyString())).thenAnswer(invocation -> {
            time.set(issuedAt.plusSeconds(900 + 61));
            return false;
        });
        String token = signedTokenForTest(7L, List.of("USER"));
        var request = path.endsWith("logout") ? post(path) : get(path);

        mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));

        verify(tokenRevocationService).isRevoked(anyString());
        verifyNoMoreInteractions(tokenRevocationService);
        verifyNoInteractions(authService);
    }
}
