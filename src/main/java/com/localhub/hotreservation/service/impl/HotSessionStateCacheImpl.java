package com.localhub.hotreservation.service.impl;

import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.service.HotSessionStateCache;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

import static com.localhub.hotreservation.service.impl.HotRedisSupport.keys;
import static com.localhub.hotreservation.service.impl.HotRedisSupport.loadScript;

/** 用同槽 Lua 初始化和结算场次状态，并按 Redis 时钟控制每秒维护限流。 */
@Service
public class HotSessionStateCacheImpl implements HotSessionStateCache {
    private static final int SESSION_KEY_COUNT = 5;
    private static final int CLAIMED_SECOND_INDEX = 1;
    private static final DefaultRedisScript<Long> INITIALIZE = loadScript("initialize", Long.class);
    private static final DefaultRedisScript<Long> SETTLE = loadScript("settle", Long.class);
    private static final DefaultRedisScript<List> CLAIM_MAINTAIN = loadScript("claim-maintain", List.class);

    private final StringRedisTemplate redis;

    public HotSessionStateCacheImpl(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 返回场次状态键，供集成测试直接检查余量与准入阶段。 */
    public static String stateKey(long sessionId) {
        return HotRedisSupport.stateKey(sessionId);
    }

    @Override
    public boolean healthy(long id) {
        return Long.valueOf(SESSION_KEY_COUNT).equals(redis.countExistingKeys(keys(id)))
                && "READY".equals(redis.opsForHash().get(stateKey(id), "phase"));
    }

    @Override
    public void initialize(long id, long generation, int remaining, long waiting,
                           long begin, long end, long start, long balanceSnapshotOffset) {
        redis.execute(INITIALIZE, keys(id),
                Long.toString(generation), Integer.toString(remaining), Long.toString(waiting),
                Long.toString(begin), Long.toString(end), Long.toString(start), Long.toString(balanceSnapshotOffset));
    }

    @Override
    public void pause(long id) {
        // 状态键缺失时也写关闭标记。healthy 仍要求五个键齐全。
        redis.opsForHash().put(stateKey(id), "phase", "PAUSED");
    }

    @Override
    public void remove(long id) {
        redis.delete(keys(id));
    }

    @Override
    public boolean settle(HotResult result) {
        return Long.valueOf(1).equals(redis.execute(SETTLE, keys(result.sessionId()),
                Long.toString(result.generation()), result.requestId(), Long.toString(result.streamOffset()),
                Integer.toString(result.remainingCapacity()), Long.toString(result.waitingCount())));
    }

    @Override
    public Long claimMaintain(long id, long generation) {
        List<?> claimed = redis.execute(CLAIM_MAINTAIN, List.of(stateKey(id)), Long.toString(generation));
        return claimed == null || claimed.isEmpty() ? null : (Long) claimed.get(CLAIMED_SECOND_INDEX);
    }
}
