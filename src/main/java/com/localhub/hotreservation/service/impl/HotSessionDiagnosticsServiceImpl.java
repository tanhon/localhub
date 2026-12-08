package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.AdminHotSessionSummary;
import com.localhub.hotreservation.dto.HotPublishBacklog;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.messaging.HotStreamDiagnostics;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotPublishQueueCache;
import com.localhub.hotreservation.service.HotSessionDiagnosticsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 查询持久状态和处理进度，保留各数据源缺失时的诊断语义。 */
@Service
public class HotSessionDiagnosticsServiceImpl implements HotSessionDiagnosticsService {
    private static final Logger log = LoggerFactory.getLogger(HotSessionDiagnosticsServiceImpl.class);

    private final HotReservationMapper mapper;
    private final HotAdmissionCache admissionCache;
    private final HotPublishQueueCache publishQueue;
    private final HotCommandLog commandLog;
    private final Clock clock;

    public HotSessionDiagnosticsServiceImpl(HotReservationMapper mapper, HotAdmissionCache admissionCache,
                                            HotPublishQueueCache publishQueue, HotCommandLog commandLog, Clock clock) {
        this.mapper = mapper;
        this.admissionCache = admissionCache;
        this.publishQueue = publishQueue;
        this.commandLog = commandLog;
        this.clock = clock;
    }

    @Override
    public List<AdminHotSessionSummary> listHotSessionSummaries() {
        return mapper.selectHotSessionSummaries();
    }

    /** 查找场次运行状态，尚无控制行时返回空。 */
    @Override
    public HotState findState(long id) {
        return mapper.selectState(id);
    }

    /** 返回已登记的控制行，缺失时报告 404。 */
    @Override
    public HotState getRequiredState(long id) {
        HotState state = findState(id);
        if (state == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点运行状态不存在");
        return state;
    }

    /** 查询场次待发布、消费和 Redis 结算积压。 */
    @Override
    public HotPublishBacklog publishBacklog(long id) {
        return publishBacklog(id, null);
    }

    /**
     *  查询待发布申请的积压诊断
     */
    @Override
    public HotPublishBacklog publishBacklog(long id, String requestId) {
        HotState state = getRequiredState(id);

        HotPublishQueueCache.PublishQueueStats stats;

        try {
            stats = publishQueue.pendingPublishStats(id, state.generation());
        } catch (DataAccessException unavailable) {
            stats = null;
        }

        HotPublishBacklog.StreamBacklog stream = streamBacklog(state);

        return new HotPublishBacklog(
                id,
                state.generation(),
                state.phase().name(),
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

    /** 用 Broker 位置与 MySQL 已提交偏移计算消费滞后。本机当前处理中的消息须匹配当前消费者授权编号且位于已提交位置之后。 */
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

    /** 读取待结算结果数量及最早一条的等待时长。查询不可用时返回 null，其他积压维度仍可显示。 */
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

    /** 依次用持久结果、本机队首和当前代临时命令判定阶段。没有足够证据时返回 UNKNOWN。 */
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

            HotCommand command = admissionCache.command(id, requestId);

            if (command != null && command.generation() == state.generation()) {
                boolean confirmed = admissionCache.accepted(id, requestId);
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

    /** 计算诊断时间与当前时刻的毫秒差。时间缺失时保留 null，时钟差导致的负值归零。 */
    private Long ageMs(Instant since) {
        return since == null ? null : Math.max(0L, Duration.between(since, clock.instant()).toMillis());
    }
}
