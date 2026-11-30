package com.localhub.auth.service;

import com.localhub.auth.dto.IssuedRefreshSession;
import com.localhub.auth.dto.RefreshOutcome;

/**
 * 管理浏览器登录的刷新令牌家族签发、严格轮换、复用撤销与 Cookie 登出。
 */
public interface RefreshTokenService {

    /**
     * 核验账号密码并同时签发访问令牌和一条新的刷新令牌家族。
     *
     * @param email       登录邮箱
     * @param rawPassword 原始密码
     * @return 访问令牌响应与待写入 Cookie 的刷新令牌
     */
    IssuedRefreshSession loginWithRefresh(String email, String rawPassword);

    /**
     * 使用当前刷新令牌执行严格轮换并签发新的访问令牌；命中历史令牌时提交撤销整条家族。
     *
     * @param rawRefreshToken Cookie 中的原始刷新令牌，可为空
     * @return 轮换结果
     */
    RefreshOutcome refresh(String rawRefreshToken);

    /**
     * 按 Cookie 中的刷新令牌幂等撤销对应家族。
     *
     * @param rawRefreshToken Cookie 中的原始刷新令牌，可为空
     */
    void revokeByToken(String rawRefreshToken);
}
