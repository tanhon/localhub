package com.localhub.auth.service.impl;

import com.localhub.auth.service.TokenRevocationService;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 使用 Redis 保存访问令牌的撤销状态。
 */
@Service
public class TokenRevocationServiceImpl implements TokenRevocationService {

    // 就绪标记和撤销键共用标签，认证可以在同一槽内一次读取两者。
    private static final String KEY_PREFIX = "localhub:auth:{auth-revocation}:";
    private static final String READY_KEY = KEY_PREFIX + "ready";
    private static final String TOKEN_KEY_PREFIX = KEY_PREFIX + "revoked:";
    private static final String MARKER = "1";
    private static final Duration RETENTION_AFTER_EXPIRY = Duration.ofSeconds(60);
    private static final Pattern TOKEN_ID_PATTERN = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );

    private final StringRedisTemplate redis;
    private final Clock clock;

    /**
     * 注入 Redis 操作组件与用于计算剩余有效期的应用时钟。
     *
     * @param redis Redis 字符串操作组件
     * @param clock 应用时钟
     */
    public TokenRevocationServiceImpl(
            StringRedisTemplate redis,
            Clock clock
    ) {
        this.redis = redis;
        this.clock = clock;
    }

    /** {@inheritDoc} */
    @Override
    public void revoke(
            String tokenId,
            Long userId,
            Instant expiresAt
    ) {
        String key = tokenKey(tokenId);

        if (userId == null || userId <= 0 || expiresAt == null) {
            throw new IllegalArgumentException("撤销令牌的身份或到期时间不合法");
        }

        var values = redis.opsForValue();
        requireReady(values.get(READY_KEY));

        Duration remaining = Duration.between(
                clock.instant(),
                expiresAt.plus(RETENTION_AFTER_EXPIRY)
        );

        if (remaining.isNegative() || remaining.isZero()) {
            return;
        }

        // 同一次 SET 写入标记和过期时间，重复撤销保留首次写入
        Duration ttl = Duration.ofMillis(Math.max(1L, remaining.toMillis()));
        Boolean inserted = values.setIfAbsent(
                key,
                MARKER,
                ttl
        );

        if (inserted == null) {
            throw new DataAccessResourceFailureException("未收到令牌撤销写入结果");
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean isRevoked(String tokenId) {
        String key = tokenKey(tokenId);

        // 同一次读取检查存储是否就绪，以及当前令牌是否已撤销
        List<String> state = redis.opsForValue().multiGet(List.of(READY_KEY, key));

        if (state == null) {
            throw new DataAccessResourceFailureException("未收到令牌撤销查询结果");
        }

        requireReady(state.getFirst());

        return state.get(1) != null;
    }

    private static String tokenKey(String tokenId) {
        if (tokenId == null || !TOKEN_ID_PATTERN.matcher(tokenId).matches()) {
            throw new IllegalArgumentException("令牌编号格式不正确");
        }

        return TOKEN_KEY_PREFIX + tokenId;
    }

    private static void requireReady(String marker) {
        if (!MARKER.equals(marker)) {
            throw new DataAccessResourceFailureException("令牌撤销存储尚未就绪");
        }
    }

}
