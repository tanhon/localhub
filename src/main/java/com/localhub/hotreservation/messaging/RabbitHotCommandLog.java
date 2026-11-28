package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotConsumerFencedException;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.messaging.HotStreamDiagnostics.Head;
import com.localhub.hotreservation.service.HotReservationCache;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.rabbitmq.stream.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * 原生 Stream 客户端：同一场次单活、有序消费，数据库位置是唯一恢复点。
 */
@Component
public class RabbitHotCommandLog implements HotCommandLog {
	private static final Logger log = LoggerFactory.getLogger(RabbitHotCommandLog.class);
	private final HotReservationProperties properties;
	private final HotReservationProcessor processor;
	private final HotReservationCache cache;
	private final JsonMapper json;
	private final Clock clock;
	private final String username, password, virtualHost;
	private final ConcurrentMap<Long, Producer> producers = new ConcurrentHashMap<>();
	private final ConcurrentMap<Long, Consumer> consumers = new ConcurrentHashMap<>();
	private final ConcurrentMap<Long, ConsumerProgress> consumerProgress = new ConcurrentHashMap<>();
	private volatile Environment environment;
	private volatile boolean closed;

	public RabbitHotCommandLog(
			HotReservationProperties properties,
			HotReservationProcessor processor,
			HotReservationCache cache,
			JsonMapper json,
			Clock clock,
			@Value("${spring.rabbitmq.username:guest}") String username,
			@Value("${spring.rabbitmq.password:guest}") String password,
			@Value("${spring.rabbitmq.virtual-host:/}") String virtualHost) {
		this.properties = properties;
		this.processor = processor;
		this.cache = cache;
		this.json = json;
		this.clock = clock;
		this.username = username;
		this.password = password;
		this.virtualHost = virtualHost;
	}

	/**
	 * 建立 Stream 客户端环境
	 */
	private synchronized Environment environment() {
		if (environment == null) {
			// 配置连接地址
			var builder =
					Environment.builder()
							.host(properties.getStreamHost())
							.port(properties.getStreamPort());

			// 多个引导地址
			if (!properties.getStreamNodes().isEmpty())
				builder.uris(
						properties.getStreamNodes().stream()
								.map(address -> "rabbitmq-stream://" + address)
								.toList()
				);

			environment =
					builder.username(username)
							.password(password)
							.virtualHost(virtualHost)
							.maxConsumersByConnection(1) // 每条连接承载一个消费者；不同场次各自订阅
							.build();
		}

		return environment;
	}

	/**
	 * 热点场次日志名称
	 */
	private String name(long id) {
		return properties.getStreamPrefix() + id;
	}

	/**
	 * 为热点场次创建场次日志及生产者、消费者接入
	 */
	@Override
	public synchronized void ensure(long id, long generation) {
		if (closed) throw new IllegalStateException("日志客户端已关闭");

		if (!producers.containsKey(id)) {
			// 配置生产者
			environment().streamCreator().stream(name(id))
					.initialMemberCount(properties.getReplicas())
					.create();

			// 写入生产者
			producers.put(
					id,
					environment().producerBuilder().stream(name(id))
							.maxUnconfirmedMessages(properties.getMaxPending())
							.enqueueTimeout(Duration.ofMillis(properties.getConfirmTimeoutMs()))
							.confirmTimeout(Duration.ofMillis(properties.getConfirmTimeoutMs()))
							.build());
		}

		if (!consumers.containsKey(id)) {
			ConsumerProgress progress = new ConsumerProgress(generation);
			Consumer consumer =
					environment().consumerBuilder().stream(name(id))
							.name("localhub-hot-processor")
							.singleActiveConsumer()
							.noTrackingStrategy()
							.consumerUpdateListener(context -> updateConsumer(id, progress, context.isActive()))
							.messageHandler((context, message) -> consume(id, progress, context, message))
							.build();

			consumerProgress.put(id, progress);
			consumers.put(id, consumer);
		}
	}

	OffsetSpecification updateConsumer(long id, ConsumerProgress progress, boolean active) {
		progress.fence(-1);
		if (!active || closed || progress.detached) return null;

		try {
			HotState state = processor.claim(id, progress.generation);
			if (state != null && progress.activate(state.consumerFence()))
				return OffsetSpecification.offset(state.processedOffset() + 1);
		} catch (RuntimeException unavailable) {
			log.warn("热点消费者接管未完成，sessionId={}，exceptionType={}", id, unavailable.getClass().getSimpleName());
		}
		progress.reattach = true;
		return null;
	}

	void consume(long id, ConsumerProgress progress, MessageHandler.Context context, Message message) {
		long deliveryFence = progress.snapshot().fence();
		if (closed || deliveryFence <= 0) return;

		long offset = context.offset();
		long timestamp = context.timestamp();
		Instant storedAt = Instant.ofEpochMilli(timestamp);
		CommandIdentity identity = CommandIdentity.from(message.getApplicationProperties());
		HotCommand command = decode(id, message, identity);
		String requestId = command == null ? identity.requestId() : command.requestId();
		Instant firstFailedAt = null;
		Instant lastFailedAt = null;
		String lastError = null;
		// 同一队首原地重试。连接接管会刷新数据库 fence，防止旧消费者提交。
		for (int attempts = 1; !closed && progress.snapshot().fence() == deliveryFence; attempts++) {
			progress.observe(deliveryFence,
					new Head(requestId, offset, storedAt, attempts, firstFailedAt, lastFailedAt, lastError));
			try {
				if (command == null) handleCorrupt(id, offset, deliveryFence, identity);
				else processor.process(command, offset, timestamp, deliveryFence);
			} catch (HotConsumerFencedException replaced) {
				progress.observe(deliveryFence, null);
				if (progress.snapshot().fence() == deliveryFence) progress.reattach = true;
				return;
			} catch (RuntimeException failure) {
				lastFailedAt = clock.instant();
				if (firstFailedAt == null) firstFailedAt = lastFailedAt;
				lastError = failure.getClass().getSimpleName();
				progress.observe(deliveryFence,
						new Head(requestId, offset, storedAt, attempts, firstFailedAt, lastFailedAt, lastError));
				log.warn("热点场次 {} 暂停于 offset={}，requestId={}，attempts={}，等待重试：{}",
						id, offset, requestId, attempts, failure.toString());
				try {
					Thread.sleep(1000);
				} catch (InterruptedException interrupted) {
					progress.observe(deliveryFence, null);
					Thread.currentThread().interrupt();
					return;
				}
				continue;
			}
			context.processed();
			progress.processed(deliveryFence, offset, clock.instant());
			return;
		}
	}

	private HotCommand decode(long id, Message message, CommandIdentity identity) {
		try {
			HotCommand command = json.readValue(message.getBodyAsBinary(), HotCommand.class);
			if (command == null || command.sessionId() != id || command.generation() <= 0
					|| command.type() == null || !HotCommandRequest.validRequestId(command.requestId())
					|| (identity.present() && !identity.matches(command))) return null;
			if (command.type() == HotCommand.Kind.MAINTAIN || command.type() == HotCommand.Kind.BARRIER)
				return command.userId() == 0 ? command : null;
			boolean requiresTarget = command.type() == HotCommand.Kind.LEAVE_WAITLIST
					|| command.type() == HotCommand.Kind.CANCEL_RESERVATION;
			if (command.userId() <= 0 || command.admittedAt() <= 0 || command.publishBefore() < command.admittedAt()
					|| requiresTarget != (command.targetId() != null)
					|| (command.targetId() != null && command.targetId() <= 0)) return null;
			return command;
		} catch (JacksonException | IllegalArgumentException | IllegalStateException | ClassCastException malformed) {
			return null;
		}
	}

	private void handleCorrupt(long id, long offset, long fence, CommandIdentity identity) {
		HotCommand original = identity.isUserRequest() ? cache.command(id, identity.requestId()) : null;
		if (original != null && original.sessionId() == id && original.userId() > 0
				&& identity.matches(original)) {
			processor.failCorrupt(original, offset, fence);
			log.error("热点日志损坏，关联申请已处理，sessionId={}，offset={}，requestId={}", id, offset, identity.requestId());
		} else if (processor.skipCorrupt(id, offset, fence)) {
			log.error("已跳过无关联的损坏热点日志，sessionId={}，offset={}，requestId={}", id, offset, identity.requestId());
		}
	}

	private record CommandIdentity(String requestId, long generation, String type) {
		static CommandIdentity from(Map<String, Object> properties) {
			if (properties == null) return new CommandIdentity(null, 0, null);
			Object request = properties.get("requestId");
			Object generation = properties.get("generation");
			Object type = properties.get("type");
			return new CommandIdentity(
					request instanceof String id && HotCommandRequest.validRequestId(id) ? id : null,
					generation instanceof Long value ? value : 0,
					type instanceof String name ? name : null);
		}

		boolean present() {
			return requestId != null && generation > 0;
		}

		boolean matches(HotCommand command) {
			return generation == command.generation() && requestId.equals(command.requestId())
					&& (type == null || type.equals(command.type().name()));
		}

		boolean isUserRequest() {
			return present() && !"BARRIER".equals(type) && !"MAINTAIN".equals(type);
		}
	}

	@Override
	public HotStreamDiagnostics diagnostics(long id) {
		String stream = name(id);
		String statsStatus = "NOT_CONNECTED";
		Long firstOffset = null;
		Long committedOffset = null;
		Long committedChunkId = null;
		Environment connected = environment;
		if (connected != null && !closed) {
			try {
				StreamStats stats = connected.queryStreamStats(stream);
				firstOffset = offsetIfAvailable(stats::firstOffset);
				committedOffset = offsetIfAvailable(stats::committedOffset);
				committedChunkId = offsetIfAvailable(stats::committedChunkId);
				statsStatus = "AVAILABLE";
			} catch (StreamDoesNotExistException missing) {
				statsStatus = "MISSING";
			} catch (RuntimeException unavailable) {
				statsStatus = "UNAVAILABLE";
			}
		}

		ConsumerProgress progress = consumerProgress.get(id);
		LocalProgress local = progress == null ? LocalProgress.EMPTY : progress.snapshot();
		boolean active = local.fence() > 0 && !closed;
		return new HotStreamDiagnostics(stream, statsStatus, firstOffset, committedOffset, committedChunkId, active,
				active ? local.fence() : null, local.processedOffset(), local.processedAt(), active ? local.head() : null);
	}

	private static Long offsetIfAvailable(LongSupplier offset) {
		try {
			return offset.getAsLong();
		} catch (NoOffsetException missing) {
			return null;
		}
	}

	/**
	 * 发布消息，并等待消息确认
	 */
	@Override
	public boolean publish(HotCommand command) {
		Producer producer = producers.get(command.sessionId());

		if (producer == null) return false;

		// 多线程下只有一个线程可以回调执行成功
		CompletableFuture<Boolean> confirmed = new CompletableFuture<>();

		try {
			var message = producer.messageBuilder();
			message.applicationProperties()
					.entry("requestId", command.requestId())
					.entry("generation", command.generation())
					.entry("type", command.type().name());
			producer.send(message.addData(json.writeValueAsBytes(command)).build(),
					status -> confirmed.complete(status.isConfirmed()));

			// 等待消息发送并接收结果
			return confirmed.get(properties.getConfirmTimeoutMs(), TimeUnit.MILLISECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();

			return false;
		} catch (ExecutionException | TimeoutException | RuntimeException uncertain) {
			log.warn("热点申请发布结果待确认，requestId={}", command.requestId());

			return false;
		}
	}

	@Override
	public Set<Long> attachedSessionIds() {
		Set<Long> ids = new HashSet<>(producers.keySet());
		ids.addAll(consumers.keySet());
		return ids;
	}

	@Override
	public boolean needsReattach(long id, long generation) {
		ConsumerProgress progress = consumerProgress.get(id);
		return progress != null && (progress.generation != generation || progress.reattach);
	}

	@Override
	public synchronized Runnable detach(long id) {
		ConsumerProgress progress = consumerProgress.remove(id);
		if (progress != null) progress.detach();

		Consumer consumer = consumers.remove(id);
		Producer producer = producers.remove(id);
		if (consumer == null && producer == null) return null;

		return () -> {
			try {
				if (consumer != null) consumer.close();
			} finally {
				if (producer != null) producer.close();
			}
		};
	}

	@Override
	public void delete(long id) {
		Runnable detached = detach(id);
		if (detached != null) detached.run();
		try {
			environment().deleteStream(name(id));
		} catch (StreamDoesNotExistException alreadyDeleted) {
			// 多实例可以重复清理同一条已排空的日志。
		}
	}

	/**
	 * Stream客户端关闭
	 */
	@PreDestroy
	public synchronized void close() {
		closed = true;

		consumerProgress.values().forEach(ConsumerProgress::detach);

		if (environment != null) environment.close();
	}

	private record LocalProgress(long fence, Long processedOffset, Instant processedAt, Head head) {
		private static final LocalProgress EMPTY = new LocalProgress(-1, null, null, null);
	}

	static final class ConsumerProgress {
		private final long generation;
		private volatile boolean reattach;
		private volatile boolean detached;

		ConsumerProgress(long generation) {
			this.generation = generation;
		}

		synchronized void detach() {
			detached = true;
			fence(-1);
		}

		synchronized boolean activate(long fence) {
			if (detached) return false;
			fence(fence);
			reattach = false;
			return true;
		}

		private final AtomicReference<LocalProgress> state = new AtomicReference<>(LocalProgress.EMPTY);

		LocalProgress snapshot() {
			return state.get();
		}

		void fence(long fence) {
			state.updateAndGet(previous -> new LocalProgress(fence, previous.processedOffset(), previous.processedAt(), null));
		}

		void observe(long fence, Head head) {
			state.updateAndGet(previous -> previous.fence() == fence
					? new LocalProgress(fence, previous.processedOffset(), previous.processedAt(), head) : previous);
		}

		void processed(long fence, long offset, Instant at) {
			state.updateAndGet(previous -> previous.fence() == fence ? new LocalProgress(fence, offset, at, null) : previous);
		}
	}
}
