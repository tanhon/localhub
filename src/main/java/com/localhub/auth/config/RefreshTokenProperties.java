package com.localhub.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 刷新令牌与浏览器 Cookie 的运行配置。
 *
 * @param ttl            刷新令牌家族有效期，默认 14 天
 * @param cookieSecure   Cookie 是否要求 HTTPS，生产保持 true，本地 HTTP 演示可在 local 配置为 false
 * @param allowedOrigins 允许携带或签发刷新令牌 Cookie 的精确页面 Origin 列表
 */
@ConfigurationProperties("localhub.auth.refresh")
public record RefreshTokenProperties(
        @DefaultValue("14d") Duration ttl,
        @DefaultValue("true") boolean cookieSecure,
        @DefaultValue List<String> allowedOrigins
) {

    public RefreshTokenProperties {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("刷新令牌有效期必须大于 0");
        }
        allowedOrigins = allowedOrigins == null
                ? List.of()
                : allowedOrigins.stream()
                .filter(origin -> origin != null && !origin.isBlank())
                .map(RefreshTokenProperties::normalizeOrigin)
                .distinct()
                .toList();
    }

    /**
     * 判断请求头中的 Origin 是否精确命中配置白名单。
     */
    public boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin.trim())) {
            return false;
        }
        String normalized = normalizeOrigin(origin);
        return Set.copyOf(allowedOrigins).contains(normalized);
    }

    private static String normalizeOrigin(String origin) {
        String trimmed = origin.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
