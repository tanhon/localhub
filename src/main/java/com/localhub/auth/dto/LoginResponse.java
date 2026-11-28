package com.localhub.auth.dto;

import java.time.Instant;

/**
 * 登录成功后返回的访问凭证和最少用户信息
 *
 * @param accessToken 原始JWT字符串，不包含Bearer前缀
 * @param tokenType 访问凭证类型，当前为Bearer
 * @param expiresAt 令牌过期时间，与JWT中的exp保持一致
 * @param userId 通过账号密码核验的用户ID
 * @param displayName 用户名称
 */
public record LoginResponse(
        String accessToken,
        String tokenType,
        Instant expiresAt,
        Long userId,
        String displayName
) {

    /**
     * 隐去访问凭证，避免打印响应对象时将JWT写入日志
     *
     * @return 不包含访问凭证的对象摘要
     */
    @Override
    public String toString() {
        return "LoginResponse[tokenType=%s, expiresAt=%s, userId=%s, accessToken=<redacted>]"
                .formatted(tokenType, expiresAt, userId);
    }
}
