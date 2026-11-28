package com.localhub.activity.controller;

import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.dto.AdminActivityResponse;
import com.localhub.activity.dto.CreateActivityRequest;
import com.localhub.activity.service.ActivityService;
import com.localhub.auth.support.JwtMvcTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 创建活动必须同时通过JWT认证与ADMIN角色授权，不使用模拟登录绕过真实转换器
 *
 * <p>普通用户和旧令牌先受权限限制，管理员通过后才检查请求体
 * 单独直接调用Controller只检查身份适配，不把它视为通过了HTTP授权
 */
@WebMvcTest(AdminActivityController.class)
class AdminActivityAuthenticationTest extends JwtMvcTestSupport {
    @Autowired
    private Clock clock;

    @MockitoBean
    private ActivityService activityService;

    @Test
    void adminRole_shouldAllowAdminAndUseSubjectAsCreator() throws Exception {
        var request = new CreateActivityRequest(1L, 2L, "城市音乐节", "活动简介", "活动详情", null);
        var now = LocalDateTime.of(2026, 10, 28, 10, 0);
        var draft = new AdminActivityResponse(100L, 1L, 2L, 10L, "城市音乐节", "活动简介", "活动详情",
                null, ActivityStatus.DRAFT, null, now, now);
        when(activityService.createDraft(10L, request)).thenReturn(draft);

        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of("ADMIN")))
                        .header("X-User-Id", "999").param("creatorId", "888")
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.creatorId").value(10))
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));
        verify(activityService).createDraft(10L, request);
        verifyNoMoreInteractions(activityService);
    }

    @Test
    void adminRole_shouldRejectLegacyTokenWithoutRoles() throws Exception {
        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, null))
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "SCOPE_ADMIN", "admin", "SUPERADMIN"})
    void adminRole_shouldNotPromoteDifferentRoleNames(String role) throws Exception {
        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of(role)))
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(activityService);
    }

    @Test
    void adminRole_shouldRejectEmptyRoles() throws Exception {
        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of()))
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(activityService);
    }

    @Test
    void adminRole_shouldIgnoreForgedRoleInHeadersQueryAndBody() throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities")
                        .header("X-Role", "ADMIN").header("X-User-Id", "10").param("roles", "ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreateBody().replace("}", ",\"roles\":[\"ADMIN\"]}")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(activityService);
    }

    @Test
    void adminRole_shouldRejectRoleTamperingWithoutNewSignature() throws Exception {
        String[] parts = signedTokenForTest(10L, List.of("USER")).split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertTrue(payload.contains("\"roles\":[\"USER\"]"));
        String changedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                payload.replace("\"USER\"", "\"ADMIN\"").getBytes(StandardCharsets.UTF_8));
        String tampered = parts[0] + "." + changedPayload + "." + parts[2];

        mockMvc.perform(post("/api/admin/activities").header(HttpHeaders.AUTHORIZATION, "Bearer " + tampered)
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(activityService);
    }

    @Test
    void adminRole_shouldRejectExpiredAdminBeforeAuthorization() throws Exception {
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("10").audience(List.of("localhub-api"))
                .issuedAt(clock.instant().minusSeconds(900)).expiresAt(clock.instant().minusSeconds(1))
                .claim("roles", List.of("ADMIN")).build();
        String expired = jwtEncoder.encode(JwtEncoderParameters.from(claims)).getTokenValue();

        mockMvc.perform(post("/api/admin/activities").header(HttpHeaders.AUTHORIZATION, "Bearer " + expired)
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}",
            "{\"categoryId\":0,\"venueId\":2,\"title\":\"活动\",\"summary\":\"简介\",\"description\":\"详情\"}",
            "{\"categoryId\":1,\"venueId\":2,\"title\":\"   \",\"summary\":\"简介\",\"description\":\"详情\"}"})
    void adminRole_shouldValidateBodyAfterAdminAuthorization(String body) throws Exception {
        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of("ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(activityService);
    }

    // 全管理路径的访问规则已迁移至ManagementAuthorizationTest，不再要求其他管理接口一律403

    @Test
    void createDraft_shouldRejectOrdinaryAuthenticatedUser() throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities")
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(activityService);
    }

    @Test
    void createDraft_shouldRequireBearerInsteadOfLegacyHeader() throws Exception {
        mockMvc.perform(post("/api/admin/activities").header("X-User-Id", "10")
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc"})
    void createDraft_shouldNotGainPermissionFromLegacyCreatorHeader(String creatorId) throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities").header("X-User-Id", creatorId)
                        .contentType(MediaType.APPLICATION_JSON).content(validCreateBody()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}",
            "{\"categoryId\":0,\"venueId\":2,\"title\":\"活动\",\"summary\":\"简介\",\"description\":\"详情\"}",
            "{\"categoryId\":1,\"venueId\":2,\"title\":\"   \",\"summary\":\"简介\",\"description\":\"详情\"}"})
    void createDraft_shouldCheckPermissionBeforeValidatingRequestBody(String body) throws Exception {
        mockMvc.perform(authenticatedPost("/api/admin/activities")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        verifyNoInteractions(activityService);
    }

    @Test
    void controllerAdapter_shouldUseJwtSubjectForDraftCreator() {
        // 直接调用不经过过滤链，因此这里只验证已给定身份后的参数传递
        Jwt principal = Jwt.withTokenValue("unit-test-only").header("alg", "HS256").subject("10").build();
        var request = new CreateActivityRequest(1L, 2L, "城市音乐节", "活动简介", "活动详情", null);
        var now = LocalDateTime.of(2026, 10, 28, 10, 0);
        var draft = new AdminActivityResponse(100L, 1L, 2L, 10L, "城市音乐节", "活动简介", "活动详情",
                null, ActivityStatus.DRAFT, null, now, now);
        when(activityService.createDraft(10L, request)).thenReturn(draft);

        var response = new AdminActivityController(activityService).createDraft(principal, request);

        assertEquals(draft, response.data());
        verify(activityService).createDraft(10L, request);
    }

    private String validCreateBody() {
        return """
                {"categoryId":1,"venueId":2,"title":"城市音乐节","summary":"活动简介","description":"活动详情"}
                """;
    }
}
