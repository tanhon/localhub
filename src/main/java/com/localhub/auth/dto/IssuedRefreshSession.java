package com.localhub.auth.dto;

import java.time.Duration;

/**
 * 签发访问令牌与刷新令牌后的内部结果，仅供控制器组装响应与 Cookie。
 *
 * @param loginResponse 返回给客户端的访问令牌及基础用户信息
 * @param refreshToken  写入 HttpOnly Cookie 的原始刷新令牌
 * @param remainingTtl  刷新家族剩余有效期，用于计算 Cookie Max-Age
 */
public record IssuedRefreshSession(
        LoginResponse loginResponse,
        String refreshToken,
        Duration remainingTtl
) {

    @Override
    public String toString() {
        return "IssuedRefreshSession[loginResponse=%s, remainingTtl=%s, refreshToken=<redacted>]"
                .formatted(loginResponse, remainingTtl);
    }
}
