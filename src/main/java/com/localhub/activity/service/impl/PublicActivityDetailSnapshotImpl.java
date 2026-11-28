package com.localhub.activity.service.impl;

import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.service.PublicActivityDetailSnapshot;
import com.localhub.activity.service.PublicActivityHotspotService;
import com.localhub.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 为配置中的热点活动缓存短时公开详情，包含场次和页面余量 */
@Service
public class PublicActivityDetailSnapshotImpl implements PublicActivityDetailSnapshot {

    private static final Logger log = LoggerFactory.getLogger(PublicActivityDetailSnapshotImpl.class);
    private static final String SNAPSHOT_TTL_MS = "5000";
    private static final RedisScript<Long> CLAIM = RedisScript.of(
            new ClassPathResource("lua/claim-public-activity-detail-warmup.lua"), Long.class);
    private static final RedisScript<Long> PUBLISH = RedisScript.of(
            new ClassPathResource("lua/publish-public-activity-detail-snapshot.lua"), Long.class);
    private static final RedisScript<Long> EVICT = RedisScript.of(
            new ClassPathResource("lua/evict-public-activity-detail-snapshot.lua"), Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final PublicActivityHotspotService hotspots;
    private final TransactionTemplate readTransaction;
    private final Clock clock;

    public PublicActivityDetailSnapshotImpl(
            StringRedisTemplate redis,
            JsonMapper json,
            PublicActivityHotspotService hotspots,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.redis = redis;
        this.json = json;
        this.hotspots = hotspots;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.clock = clock;
    }

    /**
     * 先读取热点快照，回源时才开启只读事务
     *
     * @param activityId 活动 ID
     * @param load 现有公开详情查询
     * @return 公开活动详情
     */
    @Override
    public PublicActivityDetailResponse getOrLoad(long activityId, Supplier<PublicActivityDetailResponse> load) {
        if (TransactionSynchronizationManager.isActualTransactionActive() || !isHotspot(activityId)) {
            return readTransaction.execute(status -> load.get());
        }

        List<String> keys = getKeys(activityId);
        String token = UUID.randomUUID().toString();
        boolean claimed;

        try {
            PublicActivityDetailResponse cached = read(keys.getFirst());

            if (cached != null) {
                return cached;
            }

            claimed = Long.valueOf(1).equals(redis.execute(CLAIM, keys, "0", token, SNAPSHOT_TTL_MS));

            if (!claimed) {
                // 给其他正在回填的实例一个短暂机会。如果还是未命中则回源，缓存仍由当前租约持有者负责写入。
                TimeUnit.MILLISECONDS.sleep(25);

                cached = read(keys.getFirst());

                if (cached != null) {
                    return cached;
                }
            }
        } catch (DataAccessException exception) {
            log.warn("读取活动详情快照失败，活动 ID：{}", activityId);

            claimed = false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            claimed = false;
        }

        if (!claimed) {
            return readTransaction.execute(status -> load.get());
        }

        String payload = "";

        try {
            PublicActivityDetailResponse detail = readTransaction.execute(status -> load.get());

            try {
                payload = json.writeValueAsString(detail);
            } catch (JacksonException exception) {
                log.warn("活动详情快照无法序列化，活动 ID：{}", activityId);
            }

            return detail;
        } finally {
            try {
                redis.execute(PUBLISH, keys, token, payload);
            } catch (DataAccessException exception) {
                log.warn("发布活动详情快照失败，活动 ID：{}", activityId);
            }
        }
    }

    private boolean isHotspot(long activityId) {
        try {
            return hotspots.activityIds().contains(activityId);
        } catch (BusinessException unavailable) {
            return false;
        }
    }

    /**
     * 在活动或场次的管理操作提交后撤销快照和在途回填
     *
     * @param activityId 发生变更的活动 ID
     */
    @Override
    public void evictAfterCommit(long activityId) {
        // 管理实例可能未启用热点读取，也要能撤销其他实例的快照
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    redis.execute(EVICT, getKeys(activityId));
                } catch (DataAccessException exception) {
                    log.warn("活动变更已提交，快照失效失败，活动 ID：{}", activityId);
                }
            }
        });
    }

    private PublicActivityDetailResponse read(String key) {
        String payload = redis.opsForValue().get(key);

        if (payload == null) {
            return null;
        }

        try {
            PublicActivityDetailResponse detail = json.readValue(payload, PublicActivityDetailResponse.class);

            return detail == null ? null : detail.withSessionsVisibleAt(LocalDateTime.now(clock));
        } catch (JacksonException exception) {
            log.warn("活动详情快照无法解析，键：{}", key);

            return null;
        }
    }

    private static List<String> getKeys(long activityId) {
        String key = "localhub:cache:activity:{" + activityId + "}:snapshot";

        return List.of(key, key + ":lease");
    }
}
