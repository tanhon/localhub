package com.localhub.auth.dto;

import com.localhub.common.response.ApiResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证登录响应的JSON字段和对象文本中的令牌隐藏行为
 */
class LoginResponseTest {

    private static final String TOKEN = "test-header.test-payload.test-signature";
    private static final Instant EXPIRES_AT = Instant.parse("2026-10-27T08:15:00Z");

    @Test
    void loginResponse_shouldExposeTokenAndUserSummaryInJson() {
        LoginResponse response = new LoginResponse(TOKEN, "Bearer", EXPIRES_AT, 7L, "张三");

        var json = JsonMapper.builder().build().valueToTree(ApiResponse.success(response));
        var data = json.path("data");

        assertAll(
                () -> assertEquals(200, json.path("code").asInt()),
                () -> assertEquals(TOKEN, data.path("accessToken").asString()),
                () -> assertEquals("Bearer", data.path("tokenType").asString()),
                () -> assertFalse(data.path("expiresAt").isMissingNode()),
                () -> assertFalse(data.path("expiresAt").isNull()),
                () -> assertEquals(7L, data.path("userId").asLong()),
                () -> assertEquals("张三", data.path("displayName").asString()),
                () -> assertEquals(5, data.size()),
                () -> assertFalse(data.has("password")),
                () -> assertFalse(data.has("passwordHash"))
        );
    }

    @Test
    void toString_shouldHideTokenEvenWhenWrappedInApiResponse() {
        LoginResponse response = new LoginResponse(TOKEN, "Bearer", EXPIRES_AT, 7L, "张三");

        String summary = response.toString();
        String wrappedSummary = ApiResponse.success(response).toString();

        assertAll(
                () -> assertTrue(summary.contains("accessToken=<redacted>")),
                () -> assertFalse(summary.contains(TOKEN)),
                () -> assertFalse(wrappedSummary.contains(TOKEN))
        );
    }
}
