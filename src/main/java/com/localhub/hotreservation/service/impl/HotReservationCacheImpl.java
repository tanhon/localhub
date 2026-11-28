package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.service.HotReservationCache;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/**
 * 所有跨键修改均通过同槽 Lua 完成；运行中状态不设置会重置额度的 TTL。
 */
@Service
public class HotReservationCacheImpl implements HotReservationCache {
	private static final DefaultRedisScript<Long> INITIALIZE = script("initialize", Long.class);
	private static final DefaultRedisScript<String> ADMIT = script("admit", String.class);
	private static final DefaultRedisScript<Long> ACCEPTED = script("accepted", Long.class);
	private static final DefaultRedisScript<Long> DEFER_INITIAL_PUBLISH = script("defer-initial-publish", Long.class);
	private static final DefaultRedisScript<Long> SETTLE = script("settle", Long.class);
	private static final DefaultRedisScript<List> CLAIM_PUBLISH_RETRY = script("claim-publish-retry", List.class);
	private static final DefaultRedisScript<Long> DEFER_PUBLISH_RETRY = script("defer-publish-retry", Long.class);
	private static final long PUBLISH_RETRY_LEASE_MARGIN_MS = 250;
	private static final DefaultRedisScript<List> PUBLISH_QUEUE = script("publish-queue", List.class);
	private static final DefaultRedisScript<List> CLAIM_MAINTAIN = script("claim-maintain", List.class);
	private final StringRedisTemplate redis;
	private final JsonMapper json;
	private final HotReservationProperties properties;

	public HotReservationCacheImpl(
			StringRedisTemplate redis, JsonMapper json, HotReservationProperties properties) {
		this.redis = redis;
		this.json = json;
		this.properties = properties;
	}

	/**
	 * 五个同槽键，依次为：
	 * <p>1. 准入状态，能否预约，还可以预约多少人</p>
	 * <p>2. 申请号，具体要做什么</p>
	 * <p>3. 用户索引，定位和去重申请</p>
	 * <p>4. 申请的待发布确认，存申请号，维护时需从requests中取出原命令补发</p>
	 * <p>5. 申请的后续结算，存申请号，发布确认后仍保留，直至结算脚本完成移除</p>
	 *
	 * @param id 场次ID
	 * @return 五个同槽键列表
	 */
	public static List<String> keys(long id) {
		String base = "localhub:reservation:{" + id + "}:";

		return List.of(
				base + "state",
				base + "requests",
				base + "users",
				base + "publish-pending",
				base + "inflight");
	}

	/**
	 *  定位并使用脚本
	 */
	private static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
		var script = new DefaultRedisScript<T>();

		script.setLocation(new ClassPathResource("lua/hot-reservation-" + name + ".lua"));

		script.setResultType(type);

		return script;
	}

	/**
	 * 判断缓存的同槽键数量是否符合规定以及当前状态是否为READY
	 */
	@Override
	public boolean healthy(long id) {
		return Long.valueOf(5).equals(redis.countExistingKeys(keys(id)))
				&& "READY".equals(redis.opsForHash().get(keys(id).getFirst(), "phase"));
	}

	/**
	 * 初始化数据
	 */
	@Override
	public void initialize(
			long id,
			long generation,
			int remaining,
			long waiting,
			long begin,
			long end,
			long start,
			long balanceSnapshotOffset) {
		redis.execute(
				INITIALIZE,
				keys(id),
				"" + generation,
				"" + remaining,
				"" + waiting,
				"" + begin,
				"" + end,
				"" + start,
				"" + balanceSnapshotOffset);
	}

	/**
	 *  申请能否登记到 Redis
	 */
	@Override
	public Admission admit(long id, long user, long authVersion, HotCommandRequest request,
						   boolean allowNew, long expectedGeneration) {
		String raw = redis.execute(
				ADMIT,
				keys(id),
				request.requestId(),
				"" + user,
				request.type().name(),
				request.targetId() == null ? "" : request.targetId().toString(),
				"" + id,
				"" + properties.getPublishWindowMs(),
				"" + properties.getMaxPending(),
				allowNew ? "1" : "0",
				Long.toString(authVersion),
				Long.toString(expectedGeneration),
				Long.toString(publishLeaseMs())
		);

		if ("SETTLED".equals(raw)) return new Admission(AdmissionStatus.SETTLED, null);
		if ("GENERATION_CHANGED".equals(raw)) return new Admission(AdmissionStatus.GENERATION_CHANGED, null);
		if (raw != null && raw.startsWith("NEW:"))
			return new Admission(AdmissionStatus.NEW, json.readValue(raw.substring(4), HotCommand.class));
		if (raw != null && raw.startsWith("EXISTING:"))
			return new Admission(AdmissionStatus.EXISTING, json.readValue(raw.substring(9), HotCommand.class));
		throw new BusinessException(
				"UNAVAILABLE".equals(raw) || "BUSY".equals(raw) ? ErrorCode.SERVICE_UNAVAILABLE : ErrorCode.CONFLICT,
				"热点申请未受理：" + raw);
	}

	/**
	 *  从缓存中读取命令
	 */
	@Override
	public HotCommand command(long id, String request) {
		Object value = redis.opsForHash().get(keys(id).get(1), "cmd:" + request);

		return value == null || "SETTLED".equals(value) ? null : json.readValue(value.toString(), HotCommand.class);
	}

	/**
	 *  发布是否已经确认
	 */
	@Override
	public boolean accepted(long id, String request) {
		return Boolean.TRUE.equals(
				redis.opsForHash().hasKey(keys(id).get(1), "accepted:" + request));
	}

	/**
	 *  标记确认发布
	 */
	@Override
	public void markAccepted(HotCommand c) {
		redis.execute(ACCEPTED, keys(c.sessionId()), "" + c.generation(), c.requestId());
	}

	@Override
	public void deferInitialPublish(HotCommand c) {
		redis.execute(DEFER_INITIAL_PUBLISH, keys(c.sessionId()), "" + c.generation(), c.requestId());
	}

	private long publishLeaseMs() {
		return 2 * properties.getConfirmTimeoutMs() + PUBLISH_RETRY_LEASE_MARGIN_MS;
	}

	/**
	 *  获得一个已到重试时间的命令
	 */
	@Override
	public PublishRetry claimDuePublish(long id, long generation) {
		List<?> claimed = redis.execute(
				CLAIM_PUBLISH_RETRY,
				keys(id),
				Long.toString(generation),
				Long.toString(publishLeaseMs())
		);

		if (claimed == null || claimed.isEmpty()) return null;
		return new PublishRetry(json.readValue((String) claimed.getFirst(), HotCommand.class), (Long) claimed.get(1));
	}

	@Override
	public void deferFailedPublish(PublishRetry retry) {
		HotCommand command = retry.command();
		redis.execute(DEFER_PUBLISH_RETRY, keys(command.sessionId()), Long.toString(command.generation()),
				command.requestId(), Long.toString(retry.attempt()));
	}

	@Override
	public Long claimMaintain(long id, long generation) {
		List<?> claimed = redis.execute(CLAIM_MAINTAIN, List.of(keys(id).getFirst()), Long.toString(generation));
		return claimed == null || claimed.isEmpty() ? null : (Long) claimed.get(1);
	}

	/**
	 *  统计待发布命令的数量
	 */
	@Override
	public Long pendingPublishCount(long id, long generation) {
		List<?> values = redis.execute(
				PUBLISH_QUEUE,
				keys(id),
				Long.toString(generation),
				"0" // 只查找待发总数
		);

		return values == null || values.isEmpty() ? null : (Long) values.getFirst();
	}

	/**
	 *  待发布队列的状态信息
	 */
	@Override
	public PublishQueueStats pendingPublishStats(long id, long generation) {
		List<?> values = redis.execute(
				PUBLISH_QUEUE,
				keys(id),
				Long.toString(generation),
				"1"
		);

		if (values == null || values.isEmpty()) return null;

		long pendingCount = (Long) values.getFirst();
		long dueRetryCount = (Long) values.get(1);
		if (values.size() == 2) return new PublishQueueStats(pendingCount, null, null, null, dueRetryCount);

		Long oldestRetryAttemptCount = null;
		try {
			long attempt = Long.parseLong((String) values.get(4));
			if (attempt >= 0) oldestRetryAttemptCount = attempt;
		} catch (NumberFormatException exception) {
			// 重试计数损坏时仍可显示申请号及等待时间。
		}
		return new PublishQueueStats(pendingCount, (Long) values.get(2), (String) values.get(3),
				oldestRetryAttemptCount, dueRetryCount);
	}

	/**
	 * @return 是否完成数据库同步和申请结算
	 */
	@Override
	public boolean settle(HotResult r) {
		return Long.valueOf(1)
				.equals(
						redis.execute(
								SETTLE,
								keys(r.sessionId()),
								"" + r.generation(),
								r.requestId(),
								"" + r.streamOffset(),
								"" + r.remainingCapacity(),
								"" + r.waitingCount())
				);
	}

	/**
	 * 暂停标记，不再接受新的申请
	 */
	@Override
	public void pause(long id) {
		// 即使状态已经缺失，暂停标记也不能被当作有效初始化；healthy 会检查其余键。
		redis.opsForHash().put(keys(id).getFirst(), "phase", "PAUSED");
	}

	/**
	 * 移除键值
	 */
	@Override
	public void remove(long id) {
		redis.delete(keys(id));
	}
}
