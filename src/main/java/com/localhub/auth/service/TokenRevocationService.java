package com.localhub.auth.service;

import org.springframework.dao.DataAccessException;

import java.time.Instant;

/**
 * 记录和查询访问令牌的撤销状态
 */
public interface TokenRevocationService {

    /**
     * 撤销指定令牌，参数来自服务端已验证的 JWT。
     *
     * @param tokenId   令牌编号jti
     * @param userId    令牌所属用户ID
     * @param expiresAt 令牌原始到期时间，用于计算撤销记录的存活时间
     * @throws DataAccessException 撤销存储未就绪或写入失败
     */
    void revoke(String tokenId, Long userId, Instant expiresAt);

    /**
     * 查询指定令牌是否已撤销。签名与有效期由 JWT 解码器校验。
     *
     * @param tokenId 令牌编号，须为签发器使用的小写 UUID
     * @return 存在撤销记录时返回 {@code true}
     * @throws DataAccessException 无法从撤销存储确认状态
     */
    boolean isRevoked(String tokenId);
}
