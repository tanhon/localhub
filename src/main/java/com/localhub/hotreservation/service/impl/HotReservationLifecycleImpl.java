package com.localhub.hotreservation.service.impl;

import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.HotPublishBacklog;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.messaging.HotStreamDiagnostics;
import com.localhub.hotreservation.service.HotReservationCache;
import com.localhub.hotreservation.service.HotReservationLifecycle;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 多实例重复执行安全；运行中的 Redis 缺失必须经过日志屏障才能重新初始化。
 */
@Service
public class HotReservationLifecycleImpl implements HotReservationLifecycle {
	private static final Logger log = LoggerFactory.getLogger(HotReservationLifecycleImpl.class);
	private static final int MAX_PUBLISH_RETRIES_PER_TICK = 8;
	private static final long PUBLISH_RETRY_BUDGET_MS = 500; // 新补发申请的时间上限
	private final HotReservationMapper mapper;
	private final ActivityMapper activities;
	private final ActivitySessionMapper sessions;
	private final WaitlistEntryMapper waitlists;
	private final HotReservationCache cache;
	private final HotCommandLog commandLog;
	private final HotReservationProperties properties;
	private final Clock clock;
	private final TransactionTemplate tx;
	private volatile boolean inactiveResultsFinished;

	public HotReservationLifecycleImpl(
			HotReservationMapper mapper,
			ActivityMapper activities,
			ActivitySessionMapper sessions,
			WaitlistEntryMapper waitlists,
			HotReservationCache cache,
			HotCommandLog commandLog,
			HotReservationProperties properties,
			Clock clock,
			PlatformTransactionManager manager) {
		this.mapper = mapper;
		this.activities = activities;
		this.sessions = sessions;
		this.waitlists = waitlists;
		this.cache = cache;
		this.commandLog = commandLog;
		this.properties = properties;
		this.clock = clock;
		this.tx = new TransactionTemplate(manager);
		this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
	}

	// 移除的中间态
	private static boolean isLeaving(String phase) {
		return phase.equals("REMOVAL_DRAINING") || phase.equals("DISABLING") || phase.equals("RETIRING");
	}

	// 已弃用或未开始
	private static boolean isInactive(String phase) {
		return phase.equals("DISABLED") || phase.equals("RETIRED") || phase.equals("PENDING");
	}

	/**
	 * 给活动和场次加上排他锁
	 */
	private ActivitySession lock(long id) {
		Long activity = sessions.selectActivityIdBySessionId(id);

		if (activity == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点场次不存在");

		return lock(id, activity);
	}

	private ActivitySession lock(long id, long activity) {
		activities.selectByIdForUpdate(activity);
		ActivitySession session = sessions.selectBySessionIdForUpdate(id);

		if (session == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点场次不存在");

		return session;
	}

	/**
	 *
	 * @return 需要预热的场次ID
	 */
	@Override
	public List<Long> hotspotSessionIds() {
		Set<Long> ids = new TreeSet<>(mapper.selectHotspotSessionIds());

		// 旧配置负责提供尚未登记的初始值，已移除的记录会挡住配置回填。
		for (long id : properties.getSessionIds()) {
			if (!ids.contains(id) && mapper.selectState(id) == null)
				ids.add(id);
		}

		return List.copyOf(ids);
	}

	/**
	 * 添加热点活动对应的场次
	 */
	@Override
	public HotState addHotspot(long id) {
		return tx.execute(status -> {
			ActivitySession session = lock(id);

			HotState state = mapper.selectStateForUpdate(id);

			if (state != null && isLeaving(state.phase())) {
				throw new BusinessException(ErrorCode.CONFLICT, "场次正在退出热点模式，请等待处理完成");
			}

			if (!canWarm(session) || (state != null && state.phase().equals("RETIRED"))) {
				throw new BusinessException(ErrorCode.CONFLICT, "只有预约尚未截止的已发布场次可以加入热点名单");
			}

			if (state == null) {
				// 未加入名单的场次进行初始化
				mapper.initializeState(id);

				mapper.updatePhase(id, "PENDING");
			} else if (state.phase().equals("DISABLED")) {
				// 已被停用的场次重新启用
				mapper.nextGeneration(id);

				mapper.updatePhase(id, "PENDING");
			}

			return mapper.selectState(id);
		});
	}

	/**
	 * 移除不再热门的活动和对应的场次
	 */
	@Override
	public HotState removeHotspot(long id) {
		return tx.execute(status -> {
			lock(id);
			HotState state = mapper.selectStateForUpdate(id);

			if (state == null) {
				if (!properties.getSessionIds().contains(id)) {
					throw new BusinessException(ErrorCode.NOT_FOUND, "场次未在热点名单中");
				}

				mapper.initializeState(id);

				mapper.updatePhase(id, "DISABLED");
			} else {
				switch (state.phase()) {
					case "READY", "INITIALIZING" -> startDrain(id, "REMOVAL_DRAINING");
					case "DRAINING", "RECOVERY_DRAINING" -> mapper.updatePhase(id, "REMOVAL_DRAINING");
					case "PENDING" -> mapper.updatePhase(id, "DISABLED");
					case "PAUSED", "RECOVERED" -> mapper.updatePhase(id, "DISABLING");
					default -> { /* 重复移除沿用已登记的退出进度。 */ }
				}
			}

			return mapper.selectState(id);
		});
	}

	/**
	 * 根据活动和场次的状态、时间的合法性判断是否可以预热
	 */
	private boolean canWarm(ActivitySession session) {
		return activities.selectById(session.getActivityId()).getStatus() == ActivityStatus.PUBLISHED
				&& session.getStatus() == ActivitySessionStatus.SCHEDULED
				&& LocalDateTime.now(clock).isBefore(session.getBookingEndTime());
	}

	/**
	 * 预热一个场次
	 *
	 * @param id 场次ID
	 */
	@Override
	public void warmup(long id) {
		// 配置是否启用
		if (!properties.isEnabled()) return;

		// 判断是否有预热资格
		Boolean eligible =
				tx.execute(
						status -> {
							ActivitySession session = lock(id);

							HotState state = mapper.selectStateForUpdate(id);

							// 是否未预热
							if (state == null || state.phase().equals("PENDING")) {
								if (!canWarm(session)) return false;

								mapper.initializeState(id);

								mapper.updatePhase(id, "INITIALIZING");

								return true;
							}

							// 是否处于其他不可预热状态
							return !isLeaving(state.phase()) && !isInactive(state.phase());
						});

		if (!Boolean.TRUE.equals(eligible)) return;

		if (!attach(id)) return;

		tx.executeWithoutResult(
				status -> {
					ActivitySession s = lock(id);
					HotState state = mapper.selectStateForUpdate(id);

					if (!state.phase().equals("INITIALIZING")) return;

					// 初始化预热内容
					cache.initialize(
							id,
							state.generation(),
							s.getRemainingCapacity(),
							waitlists.countWaitingBySessionId(id),
							millis(s.getBookingStartTime()),
							millis(s.getBookingEndTime()),
							millis(s.getStartTime()),
							state.processedOffset()
					);

					// 判断是否准备完成且活动与场次有效
					if (activities.selectById(s.getActivityId()).getStatus() != ActivityStatus.PUBLISHED
							|| s.getStatus() != ActivitySessionStatus.SCHEDULED) {
						cache.pause(id);
						mapper.updatePhase(id, "PAUSED");
					} else {
						mapper.updatePhase(id, "READY");
					}
				});
	}

	@Override
	public void pause(long id) {
		// false表示正常暂停
		beginPause(id, false);
	}

	private void beginPause(long id, boolean recovery) {
		tx.executeWithoutResult(
				status -> {
					lock(id);

					HotState state = mapper.selectStateForUpdate(id);

					if (state == null)
						throw new BusinessException(ErrorCode.NOT_FOUND, "热点运行状态不存在");

					if (!state.phase().equals("READY")) return;

					startDrain(id, recovery ? "RECOVERY_DRAINING" : "DRAINING");
				});
	}

	/**
	 *  开始排空
	 */
	private void startDrain(long id, String phase) {
		// 关闭redis，对新申请不再准许进入
		cache.pause(id);

		// 登记屏障信息
		mapper.requestBarrier(
				id,
				UUID.randomUUID().toString(),
				clock.millis() + properties.getPublishWindowMs() + 1000,
				phase
		);
	}

	/**
	 * 恢复热点活动及其场次
	 */
	@Override
	public void resume(long id) {
		tx.executeWithoutResult(
				status -> {
					lock(id);

					HotState state = mapper.selectStateForUpdate(id);

					if (state == null
							|| !(state.phase().equals("PAUSED")
							|| state.phase().equals("RECOVERED")))
						throw new BusinessException(ErrorCode.CONFLICT, "请等待暂停屏障完成");

					if (hasPendingPublishes(state))
						throw new BusinessException(ErrorCode.CONFLICT, "请等待上一代待发布申请处理完成");

					mapper.nextGeneration(id);
				});

		warmup(id);
	}

	/**
	 * 管理一轮热门场次的维护
	 */
	@Override
	public void tick() {
		if (!properties.isEnabled()) return;

		if (!inactiveResultsFinished) {
			try {
				mapper.finishInactiveResultsSync();
				inactiveResultsFinished = true;
			} catch (DataAccessException unavailable) {
				log.warn("历史热点结果收尾暂未完成：{}", unavailable.toString());
			}
		}

		List<Long> maintenance = mapper.selectMaintenanceSessionIds(LocalDateTime.now(clock).minusDays(7));
		for (long id : maintenance) {
			try {
				tickSession(id);
			} catch (RuntimeException failure) {
				log.warn("热点场次 {} 维护暂未完成：{}", id, failure.toString());
			}
		}
		Set<Long> locallyAttached = new HashSet<>(commandLog.attachedSessionIds());
		locallyAttached.removeAll(maintenance);
		for (long id : locallyAttached) {
			try {
				detachInactive(id);
			} catch (RuntimeException failure) {
				log.warn("热点场次 {} 本地日志摘除暂未完成：{}", id, failure.toString());
			}
		}
	}

	private void detachInactive(long id) {
		Runnable detached = tx.execute(status -> {
			Long activity = sessions.selectActivityIdBySessionId(id);
			if (activity != null) lock(id, activity);
			HotState current = mapper.selectState(id);
			if (current == null || current.phase().equals("DISABLED") || current.phase().equals("RETIRED"))
				return commandLog.detach(id);
			return null;
		});
		if (detached != null) detached.run();
	}

	/**
	 *  查询待发布申请的积压诊断
	 */
	@Override
	public HotPublishBacklog publishBacklog(long id, String requestId) {
		HotState state = mapper.selectState(id);

		if (state == null) {
			throw new BusinessException(ErrorCode.NOT_FOUND, "热点运行状态不存在");
		}

		HotReservationCache.PublishQueueStats stats;

		try {
			stats = cache.pendingPublishStats(id, state.generation());
		} catch (DataAccessException unavailable) {
			stats = null;
		}

		HotPublishBacklog.StreamBacklog stream = streamBacklog(state);
		return new HotPublishBacklog(
				id,
				state.generation(),
				state.phase(),
				stats == null ? null : stats.pendingCount(),
				stats == null ? null : stats.oldestPendingAgeMs(),
				stats == null ? null : stats.oldestRequestId(),
				stats == null ? null : stats.oldestRetryAttemptCount(),
				stats == null ? null : stats.dueRetryCount(),
				stream,
				syncBacklog(id),
				requestId == null ? null : requestProgress(state, requestId, stream.localHead())
		);
	}

	private HotPublishBacklog.StreamBacklog streamBacklog(HotState state) {
		HotStreamDiagnostics stream = commandLog.diagnostics(state.sessionId());
		long processed = state.processedOffset();
		Long committed = stream.committedOffset();
		// 偏移量差用于判断消费是否落后，不能作为业务申请笔数。
		Long lag = committed == null ? null : Math.max(0L, committed - processed);
		boolean localActive = stream.localConsumerActive()
				&& Objects.equals(stream.localConsumerFence(), state.consumerFence());
		HotStreamDiagnostics.Head head = localActive ? stream.localHead() : null;
		if (head != null && head.offset() <= processed) head = null;

		return new HotPublishBacklog.StreamBacklog(
				stream.streamName(), stream.statsStatus(), stream.firstOffset(), committed,
				stream.committedChunkId(), processed, lag, localActive,
				localActive ? stream.lastLocalProcessedOffset() : null,
				localActive ? stream.lastLocalProcessedAt() : null,
				head == null ? null : ageMs(head.storedAt()), head
		);
	}

	private HotPublishBacklog.SyncBacklog syncBacklog(long id) {
		try {
			var status = mapper.selectSyncQueueStatus(id);
			return new HotPublishBacklog.SyncBacklog(
					status.pendingCount(), status.oldestRequestId(), ageMs(status.oldestCreatedAt()));
		} catch (DataAccessException unavailable) {
			log.warn("热点场次 {} 待同步统计查询失败，exceptionType={}", id, unavailable.getClass().getSimpleName());
			return null;
		}
	}

	private HotPublishBacklog.RequestProgress requestProgress(
			HotState state, String requestId, HotStreamDiagnostics.Head head) {
		long id = state.sessionId();
		try {
			var stored = mapper.selectStoredRequestStatus(id, requestId);
			if (stored != null) {
				return new HotPublishBacklog.RequestProgress(
						requestId, stored.redisSynced() ? "COMPLETED" : "REDIS_SYNC_PENDING",
						stored.status(), stored.reason(), stored.streamOffset(),
						stored.redisSynced() ? null : ageMs(stored.createdAt()));
			}
			if (head != null && requestId.equals(head.requestId())) {
				return new HotPublishBacklog.RequestProgress(
						requestId, "STREAM_PENDING", null, head.lastError(), head.offset(), ageMs(head.storedAt()));
			}
			HotCommand command = cache.command(id, requestId);
			if (command != null && command.generation() == state.generation()) {
				boolean confirmed = cache.accepted(id, requestId);
				String stage = confirmed ? "STREAM_PENDING" : "PUBLISH_UNCONFIRMED";
				Long waiting = confirmed ? null : ageMs(Instant.ofEpochMilli(command.admittedAt()));
				return new HotPublishBacklog.RequestProgress(requestId, stage, null, null, null, waiting);
			}
		} catch (DataAccessException unavailable) {
			log.warn("热点申请诊断查询失败，sessionId={} requestId={} exceptionType={}",
					id, requestId, unavailable.getClass().getSimpleName());
		}
		return new HotPublishBacklog.RequestProgress(requestId, "UNKNOWN", null, null, null, null);
	}

	private Long ageMs(Instant since) {
		return since == null ? null : Math.max(0L, Duration.between(since, clock.instant()).toMillis());
	}

	/**
	 * 对单个热门场次进行维护
	 *
	 * @param id 场次ID
	 */
	private void tickSession(long id) {
		HotState state = mapper.selectState(id);
		if (state == null) return;

		// 优先处理移除状态
		if (state.phase().equals("DISABLING") || state.phase().equals("DISABLED")) {
			tx.executeWithoutResult(status -> {
				ActivitySession session = lock(id);

				HotState current = mapper.selectStateForUpdate(id);
					if (current == null) return;
				String phase = current.phase();

				if (phase.equals("DISABLING")) {
					if (hasPendingPublishes(current)) {
						startDrain(id, "REMOVAL_DRAINING");
						return;
					}

					cache.remove(id);

						mapper.finishResultsSync(id, current.generation());
					mapper.updatePhase(id, "DISABLED");
				} else if (phase.equals("DISABLED") && LocalDateTime.now(clock).isAfter(session.getEndTime().plusDays(7))) {
					mapper.updatePhase(id, "RETIRING");
				}
			});
			detachInactive(id);
			return;
		}

		// 判断是否已经超过七天的时限，然后删除相关日志和缓存信息，更新数据库状态
		if (state.phase().equals("RETIRING")) {
			retire(id);
			return;
		}

		// 检查日志接入情况
		if (!attach(id)) return;

		// 已初始化则完成预热过程
		if (state.phase().equals("INITIALIZING")) {
			warmup(id);
			return;
		}

		// 缓存没有准备好则暂停
		if (state.phase().equals("READY") && !cache.healthy(id)) {
			beginPause(id, true);
			return;
		}

		List<String> syncedRequestIds = new ArrayList<>();

		// 缓存未同步的数据尝试同步，记录同步成功的申请号
		for (HotResult result : mapper.selectUnsyncedResults(id)) {
			if (result.generation() < state.generation() || cache.settle(result))
				syncedRequestIds.add(result.requestId());
		}

		// 已同步的数据在数据库中标记同步成功
		if (!syncedRequestIds.isEmpty()) {
			mapper.markResultsSynced(id, syncedRequestIds);
		}

		// 同步后再尝试补发已过期的申请
		retryPendingPublishes(id, state.generation());

		if (state.phase().equals("RECOVERED")) {
			// 没有剩余的待发布申请时才恢复
			if (!hasPendingPublishes(state))
				resume(id);

			return;
		}

		// 场次处于排空阶段时，发布是否可以结束本轮排空的命令
		if ((state.phase().equals("DRAINING")
				|| state.phase().equals("RECOVERY_DRAINING")
				|| state.phase().equals("REMOVAL_DRAINING"))
				&& clock.millis() >= state.barrierAfter()) {
			// 只有处理完待发布的申请才能发布BARRIER命令
			if (hasPendingPublishes(state)) return;

			commandLog.publish(
					new HotCommand(
							id,
							state.barrierId(),
							0, // 表示此命令由系统发起
							null,
							HotCommand.Kind.BARRIER,
							null, // 没有要操作的订单或候补记录
							state.generation(),
							clock.millis(),
							Long.MAX_VALUE // 发送截止时间，默认不过期
					)
			);
		}

		ActivitySession session = sessions.selectById(id);

		if (state.phase().equals("READY")) {
			long waiting = waitlists.countWaitingBySessionId(id);

			// 处理候补任务
			long now = clock.millis();
			if (waiting > 0 && (now >= millis(session.getStartTime())
					|| (now < millis(session.getBookingEndTime()) && session.getRemainingCapacity() > 0))) {
				Long bucket = cache.claimMaintain(id, state.generation());
				if (bucket == null) return;

				// 维护余量名额，幂等处理
				String request =
						UUID.nameUUIDFromBytes(
										(id + ":maintain:" + state.generation() + ":" + bucket)
												.getBytes(StandardCharsets.UTF_8))
								.toString();

				commandLog.publish(
						new HotCommand(
								id,
								request,
								0,
								null,
								HotCommand.Kind.MAINTAIN,
								null,
								state.generation(),
								now,
								Long.MAX_VALUE
						)
				);
			} else if (now
					> millis(session.getStartTime()) + properties.getPublishWindowMs()) // 超过场次开始时间加发送窗口，进入正常排空
				beginPause(id, false);
		}

		// 已经暂停的场次，且超过七天有效期，加锁复查后标记 RETIRING
		if (state.phase().equals("PAUSED")
				&& clock.millis() > millis(session.getEndTime().plusDays(7))) {
			tx.executeWithoutResult(
					status -> {
						lock(id);

						HotState current = mapper.selectStateForUpdate(id);
						if (current.phase().equals("PAUSED") && !hasPendingPublishes(current))
							mapper.updatePhase(id, "RETIRING");
					});
		}
	}

	private void retire(long id) {
		// RETIRING 已持久化且不可恢复，attach 在同一把活动锁内会拒绝该状态。
		if (!Boolean.TRUE.equals(tx.execute(status -> {
			lock(id);
			HotState state = mapper.selectStateForUpdate(id);
			return state != null && state.phase().equals("RETIRING");
		}))) return;

		commandLog.delete(id);
		cache.remove(id);
		tx.executeWithoutResult(status -> {
			lock(id);
			HotState state = mapper.selectStateForUpdate(id);
			if (state == null || !state.phase().equals("RETIRING")) return;
			mapper.finishResultsSync(id, state.generation());
			mapper.completeRetirement(id);
		});
	}

	/**
	 * 建立日志接入，与清理共用活动锁，防止另一个实例在日志删除后又按旧状态重新创建日志。
	 */
	private boolean attach(long id) {
		AtomicReference<Runnable> detached = new AtomicReference<>();
		try {
			return Boolean.TRUE.equals(
				tx.execute(
						status -> {
							lock(id);

							HotState state = mapper.selectState(id);

							if (state == null || !state.canAttach()) return false;

							if (commandLog.needsReattach(id, state.generation()))
								detached.set(commandLog.detach(id));
							commandLog.ensure(id, state.generation());

							return true;
						}));
		} finally {
			if (detached.get() != null) detached.get().run();
		}
	}

	// 时间戳，毫秒为单位
	private long millis(LocalDateTime time) {
		return time.atZone(clock.getZone()).toInstant().toEpochMilli();
	}

	/**
	 *  补发已到重试时间的申请
	 */
	private void retryPendingPublishes(long id, long generation) {
		long started = System.nanoTime();

		for (int i = 0; i < MAX_PUBLISH_RETRIES_PER_TICK; i++) {
			// 预算时间控制何时停止启动新尝试。已经开始的发布由客户端超时收尾。
			if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= PUBLISH_RETRY_BUDGET_MS) break;

			HotReservationCache.PublishRetry retry = cache.claimDuePublish(id, generation);
			if (retry == null) break;
			HotCommand command = retry.command();
			// 沿用原截止时间，超期且首次写入日志的申请由消费者记录失败终态
			if (commandLog.publish(command)) {
				cache.markAccepted(command);
			} else {
				cache.deferFailedPublish(retry);
			}
		}
	}

	/**
	 *  查询待发布申请的总数
	 */
	private boolean hasPendingPublishes(HotState state) {
		Long count = cache.pendingPublishCount(state.sessionId(), state.generation());

		return count != null && count > 0;
	}
}
