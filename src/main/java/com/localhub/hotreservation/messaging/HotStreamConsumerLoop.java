package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotConsumerFencedException;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.messaging.HotCommandCodec.CommandIdentity;
import com.localhub.hotreservation.messaging.HotStreamDiagnostics.Head;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.rabbitmq.stream.Message;
import com.rabbitmq.stream.MessageHandler;
import com.rabbitmq.stream.OffsetSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** 从数据库位置接管消费，队首处理失败时原地重试，订阅进度随本次接管更新。 */
final class HotStreamConsumerLoop {
    private static final Logger log = LoggerFactory.getLogger(HotStreamConsumerLoop.class);
    private final HotReservationProcessor processor;
    private final HotAdmissionCache admissionCache;
    private final HotCommandCodec codec;
    private final Clock clock;
    private final BooleanSupplier closed;

    HotStreamConsumerLoop(HotReservationProcessor processor, HotAdmissionCache admissionCache,
                          HotCommandCodec codec, Clock clock, BooleanSupplier closed) {
        this.processor = processor;
        this.admissionCache = admissionCache;
        this.codec = codec;
        this.clock = clock;
        this.closed = closed;
    }

    /** 回调进入时先清空旧的消费者授权编号。成为活跃订阅后领取新编号，从 MySQL 已提交偏移加一处继续；接管失败则标记待重新接入。 */
    OffsetSpecification updateConsumer(long id, ConsumerProgress progress, boolean active) {
        progress.fence(-1);
        if (!active || closed.getAsBoolean() || progress.detached) return null;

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

    /**
     * 持本次投递对应的消费者授权编号原地处理当前消息。成功提交后确认消费，系统故障每秒重试同一条。
     * 授权编号变化、被新消费者替换、客户端关闭或线程中断时结束本次回调。
     */
    void consume(long id, ConsumerProgress progress, MessageHandler.Context context, Message message) {
        long deliveryFence = progress.snapshot().fence();
        if (closed.getAsBoolean() || deliveryFence <= 0) return;

        long offset = context.offset();
        long timestamp = context.timestamp();
        Instant storedAt = Instant.ofEpochMilli(timestamp);
        CommandIdentity identity = CommandIdentity.from(message.getApplicationProperties());
        HotCommand command = codec.decode(id, message, identity);
        String requestId = command == null ? identity.requestId() : command.requestId();
        Instant firstFailedAt = null;
        Instant lastFailedAt = null;
        String lastError = null;
        // 同一队首原地重试。连接接管会刷新数据库 fence，防止旧消费者提交。
        for (int attempts = 1; !closed.getAsBoolean() && progress.snapshot().fence() == deliveryFence; attempts++) {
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

    /** 按消息属性尝试关联 Redis 中的原用户命令。能关联则记失败供结算，否则只推进偏移。 */
    private void handleCorrupt(long id, long offset, long fence, CommandIdentity identity) {
        HotCommand original = identity.isUserRequest() ? admissionCache.command(id, identity.requestId()) : null;
        if (original != null && original.sessionId() == id && original.userId() > 0
                && identity.matches(original)) {
            processor.failCorrupt(original, offset, fence);
            log.error("热点日志损坏，关联申请已处理，sessionId={}，offset={}，requestId={}", id, offset, identity.requestId());
        } else if (processor.skipCorrupt(id, offset, fence)) {
            log.error("已跳过无关联的损坏热点日志，sessionId={}，offset={}，requestId={}", id, offset, identity.requestId());
        }
    }

    record LocalProgress(long fence, Long processedOffset, Instant processedAt, Head head) {
        static final LocalProgress EMPTY = new LocalProgress(-1, null, null, null);
    }

    /** 每次订阅独有的接管状态与诊断快照。迟到回调必须匹配快照里的消费者授权编号才能更新进度。 */
    static final class ConsumerProgress {
        private final long generation;
        private volatile boolean reattach;
        private volatile boolean detached;

        ConsumerProgress(long generation) {
            this.generation = generation;
        }

        /** 订阅代次变化或接管失败时通知维护任务重新接入。 */
        boolean needsReattach(long expectedGeneration) {
            return generation != expectedGeneration || reattach;
        }

        /** 永久注销本订阅的接管资格，并清除正在处理的消息快照。 */
        synchronized void detach() {
            detached = true;
            fence(-1);
        }

        /** 仅为仍处于接入状态的订阅写入新的消费者授权编号，并清除待重新接入标记。 */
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

        /** 仅在本次投递的授权编号仍有效时更新本机当前消息及重试进度。 */
        void observe(long fence, Head head) {
            state.updateAndGet(previous -> previous.fence() == fence
                    ? new LocalProgress(fence, previous.processedOffset(), previous.processedAt(), head) : previous);
        }

        /** 提交后记录本机已处理偏移和时刻，清除当前处理中的消息快照。 */
        void processed(long fence, long offset, Instant at) {
            state.updateAndGet(previous -> previous.fence() == fence ? new LocalProgress(fence, offset, at, null) : previous);
        }
    }
}
