package com.localhub.auth.config;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 处理刷新令牌 Cookie 的读写、清除与浏览器 Origin 校验。
 */
@Component
public class RefreshTokenCookieSupport {

    public static final String COOKIE_NAME = "localhub_refresh";
    public static final String COOKIE_PATH = "/api/auth/refresh";

    private final RefreshTokenProperties properties;

    public RefreshTokenCookieSupport(RefreshTokenProperties properties) {
        this.properties = properties;
    }

    /**
     * 登录请求的来源分类：无 Origin 走纯 Bearer 登录，命中白名单签发 Cookie，其他 Origin 拒绝。
     */
    public enum LoginOriginDecision {
        ABSENT,
        ALLOWED,
        FORBIDDEN
    }

    public LoginOriginDecision classifyLoginOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return LoginOriginDecision.ABSENT;
        }
        return properties.isAllowedOrigin(origin)
                ? LoginOriginDecision.ALLOWED
                : LoginOriginDecision.FORBIDDEN;
    }

    public boolean isAllowedOrigin(String origin) {
        return properties.isAllowedOrigin(origin);
    }

    public String extractRefreshToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public ResponseCookie buildCookie(String rawToken, Duration remainingTtl) {
        long maxAgeSeconds = Math.max(1L, remainingTtl.toSeconds());
        return ResponseCookie.from(COOKIE_NAME, rawToken)
                .httpOnly(true)
                .secure(properties.cookieSecure())
                .sameSite("Strict")
                .path(COOKIE_PATH)
                .maxAge(maxAgeSeconds)
                .build();
    }

    public ResponseCookie clearCookie() {
        return ResponseCookie.from(COOKIE_NAME, "")
                .httpOnly(true)
                .secure(properties.cookieSecure())
                .sameSite("Strict")
                .path(COOKIE_PATH)
                .maxAge(0)
                .build();
    }
}
