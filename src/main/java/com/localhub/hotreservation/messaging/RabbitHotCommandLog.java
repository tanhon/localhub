package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.messaging.HotStreamConsumerLoop.ConsumerProgress;
import com.localhub.hotreservation.messaging.HotStreamConsumerLoop.LocalProgress;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.rabbitmq.stream.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/**
 * 管理 Stream 客户端、场次注册与发布确认。每个订阅持有自己的消费进度。
 */
@Component
public class RabbitHotCommandLog implements HotCommandLog {
	private static final Logger log = LoggerFactory.getLogger(RabbitHotCommandLog.class);
	private final HotReservationProperties properties;
	private final HotCommandCodec codec;
	private final HotStreamConsumerLoop consumerLoop;
	private final String username, password, virtualHost;
	private final ConcurrentMap<Long, Producer> producers = new ConcurrentHashMap<>();
	private final ConcurrentMap<Long, Consumer> consumers = new ConcurrentHashMap<>();
	private final ConcurrentMap<Long, ConsumerProgress> consumerProgress = new ConcurrentHashMap<>();
	private volatile Environment environment;
	private volatile boolean closed;

	public RabbitHotCommandLog(
			HotReservationProperties properties,
			HotReservationProcessor processor,
			HotAdmissionCache admissionCache,
			JsonMapper json,
			Clock clock,
			@Value("${spring.rabbitmq.username:guest}") String username,
			@Value("${spring.rabbitmq.password:guest}") String password,
			@Value("${spring.rabbitmq.virtual-host:/}") String virtualHost) {
		this.properties = properties;
		this.codec = new HotCommandCodec(json);
		this.consumerLoop = new HotStreamConsumerLoop(processor, admissionCache, codec, clock, () -> closed);
		this.username = username;
		this.password = password;
		this.virtualHost = virtualHost;
	}

	/** 首次需要 Stream 时建立并复用本机连接环境，配置多地址时由客户端选择可达节点。 */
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

	/** 用配置前缀和场次 ID 拼接 Stream 名称。场次切换代次后沿用同一条持久日志。 */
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
							.consumerUpdateListener(context -> consumerLoop.updateConsumer(id, progress, context.isActive()))
							.messageHandler((context, message) -> consumerLoop.consume(id, progress, context, message))
							.build();

			consumerProgress.put(id, progress);
			consumers.put(id, consumer);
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

	/** Broker 未提供该项偏移时返回 null，让诊断保留其他可读的统计字段。 */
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
			producer.send(codec.encode(producer.messageBuilder(), command),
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
		return progress != null && progress.needsReattach(generation);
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
}
