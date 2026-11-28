package com.localhub.category.service.impl;

import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.service.PublicCategoryCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** 缓存公开接口返回的分类列表 */
@Service
class PublicCategoryCacheImpl implements PublicCategoryCache {

    private static final Logger log = LoggerFactory.getLogger(PublicCategoryCacheImpl.class);
    private static final String KEY = "localhub:cache:categories";
    // 标签与完整列表键相同，让 MGET 和两个 Lua 脚本可以在同一槽执行
    private static final String VERSION_KEY = "{" + KEY + "}:version";
    private static final List<String> CACHE_KEYS = List.of(KEY, VERSION_KEY);
    // 分类变更在提交后主动失效，TTL 用于回收未及时失效的缓存
    private static final Duration TTL = Duration.ofMinutes(10);

    private static final DefaultRedisScript<Long> EVICT;
    private static final DefaultRedisScript<Long> REFILL_IF_CURRENT;
    // 用于反序列化时指明转化后的类型
    private static final TypeReference<List<ActivityCategoryResponse>> CATEGORY_LIST_TYPE =
            new TypeReference<>() {};

    static {
        EVICT = new DefaultRedisScript<>();
        EVICT.setResultType(Long.class);
        EVICT.setLocation(new ClassPathResource("lua/evict-public-category-cache.lua"));

        REFILL_IF_CURRENT = new DefaultRedisScript<>();
        REFILL_IF_CURRENT.setResultType(Long.class);
        REFILL_IF_CURRENT.setLocation(new ClassPathResource("lua/refill-public-category-cache.lua"));
    }

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;

    PublicCategoryCacheImpl(
            StringRedisTemplate redis,
            JsonMapper jsonMapper
    ) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 先查缓存，未命中时查数据库，版本未变才回填列表
     */
    @Override
    public List<ActivityCategoryResponse> getOrLoad(Supplier<List<ActivityCategoryResponse>> loadCategories) {
        // 事务内直接读取数据库，避免把未提交的数据写进共享缓存（事务内读取，不算是脏读）
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return loadCategories.get();
        }

        List<String> snapshot;
        try {
            snapshot = redis.opsForValue().multiGet(CACHE_KEYS);
        } catch (DataAccessException exception) {
            log.warn("读取公开分类缓存失败。原因：{}", exception.toString());

            // 无法读取缓存内容时，查询数据库的信息并返回
            return loadCategories.get();
        }

        // 未取得缓存
        if (snapshot == null) {
            return loadCategories.get();
        }

        // 命中缓存
        String json = snapshot.getFirst();
        if (json != null) {
            try {
                List<ActivityCategoryResponse> cached = jsonMapper.readValue(json, CATEGORY_LIST_TYPE);

                if (cached != null) {
                    return cached;
                }
            } catch (JacksonException exception) {
                log.warn("公开分类缓存无法解析，将从数据库重新加载");
            }
        }

        // 查库前读取版本，之后在同一脚本内完成比较与写入
        String version = Objects.requireNonNullElse(snapshot.get(1), "0");
        List<ActivityCategoryResponse> categories = loadCategories.get();
        try {
            redis.execute(
                    REFILL_IF_CURRENT,
                    CACHE_KEYS,
                    version,
                    jsonMapper.writeValueAsString(categories),
                    Long.toString(TTL.toMillis())
            );
        } catch (DataAccessException | JacksonException exception) {
            log.warn("写入公开分类缓存失败，原因：{}", exception.toString());
        }

        return categories;
    }

    /**
     * 在分类写事务提交后，原子地推进版本并删除旧列表
     */
    @Override
    public void evictAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            redis.execute(EVICT, CACHE_KEYS);
                        } catch (DataAccessException exception) {
                            log.warn("分类已提交，公开分类缓存失效失败，原因：{}", exception.toString());
                        }
                    }
                }
        );
    }
}
