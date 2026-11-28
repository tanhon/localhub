package com.localhub.activity.service.impl;

import com.localhub.activity.mapper.model.PublicActivityDetailRow;
import com.localhub.activity.service.PublicActivityDetailCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 缓存已发布活动的展示资料，场次实时数据由数据库提供
 */
@Service
public class PublicActivityDetailCacheImpl implements PublicActivityDetailCache {

	private static final Logger log = LoggerFactory.getLogger(PublicActivityDetailCacheImpl.class);
	private static final Duration TTL = Duration.ofMinutes(10);
	private static final long TTL_JITTER_SECONDS = 120;
	private static final String WARMUP_REFRESH_AHEAD_MS = Long.toString(Duration.ofMinutes(2).toMillis());
	private static final String WARMUP_LEASE_MS = Long.toString(Duration.ofSeconds(30).toMillis());
	private static final RedisScript<Long> CLAIM_WARMUP = RedisScript.of(
			new ClassPathResource("lua/claim-public-activity-detail-warmup.lua"), Long.class);
	private static final RedisScript<Long> PUBLISH_WARMUP = RedisScript.of(
			new ClassPathResource("lua/publish-public-activity-detail-warmup.lua"), Long.class);

	private final StringRedisTemplate redis;
	private final JsonMapper jsonMapper;

	PublicActivityDetailCacheImpl(
			StringRedisTemplate redis,
			JsonMapper jsonMapper
	) {
		this.redis = redis;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * 按当前数据库版本读取资料。未命中时，仅回填同一版本的结果
	 */
	@Override
	public PublicActivityDetailRow getOrLoad(
			long activityId,
			String version,
			Supplier<PublicActivityDetailRow> load
	) {
		// 只有实际事务存在且标记为可写时，才读取数据库避免把未提交的数据写入缓存
		if (TransactionSynchronizationManager.isActualTransactionActive()
				&& !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
			return load.get();
		}

		String key = detailKey(activityId, version);

		try {
			String cached = redis.opsForValue().get(key);

            if (cached != null) {
				PublicActivityDetailRow detail = jsonMapper.readValue(cached, PublicActivityDetailRow.class);

				if (detail != null && version.equals(detail.getDetailVersion())) {
					return detail;
				}
			}
		} catch (DataAccessException exception) {
			log.warn("读取活动资料缓存失败，活动 ID：{}", activityId);

			return load.get();
		} catch (JacksonException exception) {
			log.warn("活动资料缓存无法解析，将重新加载。活动 ID：{}", activityId);
		}

		PublicActivityDetailRow detail = load.get();

		if (detail != null && version.equals(detail.getDetailVersion())) {
			try {
				redis.opsForValue().set(key, jsonMapper.writeValueAsString(detail), nextExpiry());
			} catch (DataAccessException | JacksonException exception) {
				log.warn("回填活动资料缓存失败。活动 ID：{}", activityId);
			}
		}
		return detail;
	}

	/**
	 * 缓存缺失或临近过期时，由取得租约的实例加载资料并回填
	 *
	 * @param activityId 活动 ID
	 * @param version 本轮从数据库读取的资料版本
	 * @param load 完整资料查询
	 */
	@Override
	public void warmIfNeeded(long activityId, String version, Supplier<PublicActivityDetailRow> load) {
		String key = detailKey(activityId, version);
		List<String> keys = List.of(key, key + ":warmup-lease");
		String token = UUID.randomUUID().toString();
		Long claimed = redis.execute(CLAIM_WARMUP, keys, WARMUP_REFRESH_AHEAD_MS, token, WARMUP_LEASE_MS);

		if (!Long.valueOf(1).equals(claimed)) {
			return;
		}

		PublicActivityDetailRow detail = load.get();

		if (detail != null && version.equals(detail.getDetailVersion())) {
			redis.execute(PUBLISH_WARMUP, keys, token, WARMUP_REFRESH_AHEAD_MS,
					jsonMapper.writeValueAsString(detail), Long.toString(nextExpiry().toMillis()));
		}
	}

	private static String detailKey(long activityId, String version) {
		return "localhub:cache:activity:{" + activityId + "}:detail:" + version;
	}

	private static Duration nextExpiry() {
		return TTL.plusSeconds(ThreadLocalRandom.current().nextLong(TTL_JITTER_SECONDS + 1));
	}
}
