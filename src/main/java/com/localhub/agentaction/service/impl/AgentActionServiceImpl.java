package com.localhub.agentaction.service.impl;

import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.domain.ActivitySessionStatus;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.agentaction.domain.AgentAction;
import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.domain.AgentActionType;
import com.localhub.agentaction.dto.AgentActionCard;
import com.localhub.agentaction.dto.AgentActionError;
import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.dto.AgentActionResult;
import com.localhub.agentaction.dto.PrepareAgentActionRequest;
import com.localhub.agentaction.mapper.AgentActionMapper;
import com.localhub.agentaction.service.AgentActionService;
import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.reservation.service.ReservationService;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/** 维护 Agent 操作账本及普通预约的确认结果 */
@Service
public class AgentActionServiceImpl implements AgentActionService {
    private final AgentActionMapper agentActionMapper;
    private final ActivitySessionMapper activitySessionMapper;
    private final ActivityMapper activityMapper;
    private final VenueMapper venueMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final ReservationService reservationService;
    private final AccountWriteGuard accountWriteGuard;
    private final JsonMapper json;
    private final Clock clock;
    private final TransactionTemplate writeTransaction;
	private final long ttlSeconds;
    private final int lowCapacityThreshold;

    /** 注入操作账本及预检依赖，并配置短事务和准备有效期 */
    public AgentActionServiceImpl(
            AgentActionMapper agentActionMapper,
            ActivitySessionMapper activitySessionMapper,
            ActivityMapper activityMapper,
            VenueMapper venueMapper,
            ReservationOrderMapper reservationOrderMapper,
            WaitlistEntryMapper waitlistEntryMapper,
            ReservationService reservationService,
            AccountWriteGuard accountWriteGuard,
            JsonMapper json,
            Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${localhub.agent-action.ttl-seconds:300}") long ttlSeconds,
            @Value("${localhub.agent-action.low-capacity-threshold:5}") int  lowCapacityThreshold
    ) {
        this.agentActionMapper = agentActionMapper;
        this.activitySessionMapper = activitySessionMapper;
        this.activityMapper = activityMapper;
        this.venueMapper = venueMapper;
        this.reservationOrderMapper = reservationOrderMapper;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.reservationService = reservationService;
        this.accountWriteGuard = accountWriteGuard;
        this.json = json;
        this.clock = clock;
        this.writeTransaction = new TransactionTemplate(transactionManager);
	    this.writeTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.writeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("localhub.agent-action.ttl-seconds 必须大于0");
        }
        this.ttlSeconds = ttlSeconds;
        if (lowCapacityThreshold < 0) {
            throw new IllegalArgumentException("localhub.agent-action.low-capacity-threshold 不能小于0");
        }
        this.lowCapacityThreshold = lowCapacityThreshold;
    }

    @Override
    public AgentActionResponse prepare(long userId, PrepareAgentActionRequest request) {
        validateActionType(request);

        AgentAction existing = agentActionMapper.selectByPrepareRequestId(userId, request.prepareRequestId());

        if (existing != null) {
            return replay(existing, request);
        }

        AgentActionCard card = preflight(userId, request);
        AgentAction action = newPendingAction(userId, request, card);

        try {
            writeTransaction.executeWithoutResult(status -> {
                if (agentActionMapper.insert(action) != 1) {
                    throw new IllegalStateException("操作账本写入失败");
                }
            });
        } catch (DuplicateKeyException exception) {
            // 插入事务已回滚，用已提交记录判断是重放还是同键不同参数
            AgentAction committed = agentActionMapper.selectByPrepareRequestId(userId, request.prepareRequestId());

            if (committed == null) {
                throw exception;
            }

            return replay(committed, request);
        }

        return toResponse(action);
    }

    @Override
    public AgentActionResponse get(long userId, String actionId) {
        AgentAction action = agentActionMapper.selectOwned(canonicalActionId(actionId), userId);

        if (action == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "操作记录不存在");
        }

        return toResponse(action);
    }

    @Override
    public AgentActionResponse reject(long userId, String actionId) {
        String id = canonicalActionId(actionId);
        RejectOutcome outcome = writeTransaction.execute(status -> rejectLocked(userId, id));

        // 到这里事务已经提交，过期对应的 409 不会回滚状态更新
        return switch (outcome.decision()) {
            case NOT_FOUND -> throw new BusinessException(ErrorCode.NOT_FOUND, "操作记录不存在");
            case REJECTED -> toResponse(outcome.action());
            case EXPIRED_NOW -> throw new BusinessException(ErrorCode.CONFLICT, "操作已过期");
            case CONFLICT -> throw new BusinessException(ErrorCode.CONFLICT, "当前操作状态不允许拒绝");
        };
    }

    @Override
    public AgentActionResponse confirm(long userId, String actionId, String authVersion) {
        String id = canonicalActionId(actionId);
        ConfirmOutcome outcome;

        try {
            outcome = writeTransaction.execute(status -> confirmLocked(userId, id, authVersion));
        } catch (BusinessException exception) {
            if (!isDeterministicFailure(exception)) {
                throw exception;
            }

            // 预约失败已回滚，重新锁定账本后才能判断是否写入失败结果。
            outcome = writeTransaction.execute(status -> recordFailure(userId, id, authVersion, exception));
        }

        return switch (outcome.decision()) {
            case SNAPSHOT -> toResponse(outcome.action());
            case NOT_FOUND -> throw new BusinessException(ErrorCode.NOT_FOUND, "操作记录不存在");
            case CONFLICT -> throw new BusinessException(ErrorCode.CONFLICT, "当前操作状态不允许确认");
            case EXPIRED_NOW -> throw new BusinessException(ErrorCode.CONFLICT, "操作已过期");
            case UNSUPPORTED_TYPE -> throw new BusinessException(ErrorCode.BAD_REQUEST, "当前版本暂不支持确认该操作类型");
        };
    }

    private ConfirmOutcome confirmLocked(long userId, String id, String authVersion) {
        AgentAction action = agentActionMapper.selectOwnedForUpdate(id, userId);

        if (action == null || action.getStatus() != AgentActionStatus.PENDING) {
            accountWriteGuard.requireCurrent(userId, authVersion);
            return confirmNonPending(action);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if (!now.isBefore(action.getExpiresAt().toInstant(ZoneOffset.UTC))) {
            accountWriteGuard.requireCurrent(userId, authVersion);
            if (agentActionMapper.updatePendingStatus(id, userId, AgentActionStatus.EXPIRED,
                    LocalDateTime.ofInstant(now, ZoneOffset.UTC)) != 1) {
                throw new IllegalStateException("已锁定的待确认操作未能更新");
            }
            return new ConfirmOutcome(ConfirmDecision.EXPIRED_NOW, null);
        }

        if (action.getActionType() != AgentActionType.RESERVE) {
            accountWriteGuard.requireCurrent(userId, authVersion);
            return new ConfirmOutcome(ConfirmDecision.UNSUPPORTED_TYPE, null);
        }

        // 预约服务按活动、场次、账号的顺序加锁并复核账号版本。
        ReservationResponse reservation = reservationService.createReservation(
                userId, new CreateReservationRequest(action.getSessionId()), authVersion);
        String resultJson = json.writeValueAsString(new AgentActionResult(reservation.id(), null));
        LocalDateTime confirmedAt = nowUtc();
        if (agentActionMapper.markSucceeded(id, userId, resultJson, confirmedAt, confirmedAt) != 1) {
            throw new IllegalStateException("已锁定的待确认操作未能保存成功结果");
        }

        action.setStatus(AgentActionStatus.SUCCEEDED);
        action.setResultJson(resultJson);
        action.setErrorCode(null);
        action.setErrorMessage(null);
        action.setConfirmedAt(confirmedAt);
        action.setUpdatedAt(confirmedAt);
        return new ConfirmOutcome(ConfirmDecision.SNAPSHOT, action);
    }

    private ConfirmOutcome recordFailure(long userId, String id, String authVersion, BusinessException exception) {
        AgentAction action = agentActionMapper.selectOwnedForUpdate(id, userId);
        accountWriteGuard.requireCurrent(userId, authVersion);

        if (action == null || action.getStatus() != AgentActionStatus.PENDING) {
            return confirmNonPending(action);
        }

        String errorCode = exception.getErrorCode().name();
        String errorMessage = truncateErrorMessage(exception);
        LocalDateTime confirmedAt = nowUtc();
        if (agentActionMapper.markFailed(id, userId, errorCode, errorMessage, confirmedAt, confirmedAt) != 1) {
            throw new IllegalStateException("已锁定的待确认操作未能保存失败结果");
        }

        action.setStatus(AgentActionStatus.FAILED);
        action.setResultJson(null);
        action.setErrorCode(errorCode);
        action.setErrorMessage(errorMessage);
        action.setConfirmedAt(confirmedAt);
        action.setUpdatedAt(confirmedAt);
        return new ConfirmOutcome(ConfirmDecision.SNAPSHOT, action);
    }

    private static ConfirmOutcome confirmNonPending(AgentAction action) {
        if (action == null) {
            return new ConfirmOutcome(ConfirmDecision.NOT_FOUND, null);
        }

        return switch (action.getStatus()) {
            case SUCCEEDED, FAILED -> new ConfirmOutcome(ConfirmDecision.SNAPSHOT, action);
            default -> new ConfirmOutcome(ConfirmDecision.CONFLICT, null);
        };
    }

    private static boolean isDeterministicFailure(BusinessException exception) {
        ErrorCode code = exception.getErrorCode();
        return code == ErrorCode.CONFLICT || code == ErrorCode.NOT_FOUND;
    }

    private static String truncateErrorMessage(BusinessException exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return exception.getErrorCode().getDefaultMessage();
        }

        int limit = 255;
        if (message.length() <= limit) {
            return message;
        }
        int end = Character.isHighSurrogate(message.charAt(limit - 1)) ? limit - 1 : limit;
        return message.substring(0, end);
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static void validateActionType(PrepareAgentActionRequest request) {
        if (request.actionType() != AgentActionType.RESERVE && request.actionType() != AgentActionType.JOIN_WAITLIST) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "当前版本暂不支持该操作类型");
        }

        if (request.targetId() != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "目标记录ID与操作类型不匹配");
        }
    }

    private AgentActionResponse replay(AgentAction action, PrepareAgentActionRequest request) {
        if (action.getActionType() != request.actionType()
                || !Objects.equals(action.getSessionId(), request.sessionId())
                || !Objects.equals(action.getTargetId(), request.targetId())) {
            throw new BusinessException(ErrorCode.CONFLICT, "重复的准备请求参数不一致");
        }

        return toResponse(action);
    }

    private AgentActionCard preflight(long userId, PrepareAgentActionRequest request) {
        Long sessionId = request.sessionId();
        ActivitySession session = activitySessionMapper.selectById(sessionId);

        if (session == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动场次不存在");
        }

        Activity activity = activityMapper.selectById(session.getActivityId());
        validateEligibility(activity, session, LocalDateTime.now(clock));

        if (activitySessionMapper.isHotSession(sessionId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "该场次已启用热点模式，请使用热点申请接口");
        }

        if (reservationOrderMapper.countConfirmedByUserIdAndSessionId(userId, sessionId) > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "你已经预约过该场次");
        }

        validateCapacityAndQueue(userId, request.actionType(), session);

        String venueName = venueMapper.selectById(activity.getVenueId()).getName();

        return new AgentActionCard(
                activity.getId(),
                activity.getTitle(),
                venueName,
                session.getStartTime().atZone(clock.getZone()).toInstant(),
                session.getEndTime().atZone(clock.getZone()).toInstant(),
                session.getRemainingCapacity(),
                summarize(request.actionType(), session.getRemainingCapacity())
        );
    }

    private static void validateEligibility(Activity activity, ActivitySession session, LocalDateTime now) {
        if (activity == null || activity.getStatus() != ActivityStatus.PUBLISHED) {
            throw new BusinessException(ErrorCode.CONFLICT, "活动尚未发布或已经取消");
        }
        if (session.getStatus() != ActivitySessionStatus.SCHEDULED) {
            throw new BusinessException(ErrorCode.CONFLICT, "活动场次状态不允许申请");
        }
        if (!session.getStartTime().isAfter(now)) {
            throw new BusinessException(ErrorCode.CONFLICT, "活动场次已经开始");
        }
        if (now.isBefore(session.getBookingStartTime())) {
            throw new BusinessException(ErrorCode.CONFLICT, "预约尚未开放");
        }
        if (!now.isBefore(session.getBookingEndTime())) {
            throw new BusinessException(ErrorCode.CONFLICT, "预约已经截止");
        }
    }

    private void validateCapacityAndQueue(long userId, AgentActionType type, ActivitySession session) {
        Long sessionId = session.getId();

        if (type == AgentActionType.RESERVE) {
            if (session.getRemainingCapacity() <= 0) {
                throw new BusinessException(ErrorCode.CONFLICT, "场次名额不足");
            }

            if (waitlistEntryMapper.countWaitingBySessionId(sessionId) > 0) {
                throw new BusinessException(ErrorCode.CONFLICT, "该场次已有候补队列，请申请候补或等待候补处理");
            }

            return;
        }

        if (waitlistEntryMapper.countWaitingByUserIdAndSessionId(userId, sessionId) > 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "你已经在该场次的候补队列中");
        }

        if (session.getRemainingCapacity() > 0 && waitlistEntryMapper.countWaitingBySessionId(sessionId) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "场次仍有名额，请直接预约");
        }
    }

    private String summarize(AgentActionType type, int remainingCapacity) {
        if (type == AgentActionType.JOIN_WAITLIST) {
            return "准备加入候补。";
        }

        if (remainingCapacity <= lowCapacityThreshold) {
            return "准备预约，当前名额较少，请及时确认。";
        }

        return "准备预约。";
    }

    private AgentAction newPendingAction(long userId, PrepareAgentActionRequest request, AgentActionCard card) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        AgentAction action = new AgentAction();
        action.setId(UUID.randomUUID().toString());
        action.setUserId(userId);
        action.setPrepareRequestId(request.prepareRequestId());
        action.setActionType(request.actionType());
        action.setSessionId(request.sessionId());
        action.setTargetId(request.targetId());
        action.setStatus(AgentActionStatus.PENDING);
        action.setSummaryJson(json.writeValueAsString(card));
        action.setExpiresAt(LocalDateTime.ofInstant(now.plusSeconds(ttlSeconds), ZoneOffset.UTC));
        action.setCreatedAt(LocalDateTime.ofInstant(now, ZoneOffset.UTC));
        action.setUpdatedAt(action.getCreatedAt());
        return action;
    }

    private RejectOutcome rejectLocked(long userId, String id) {
        AgentAction action = agentActionMapper.selectOwnedForUpdate(id, userId);

        if (action == null) {
            return new RejectOutcome(RejectDecision.NOT_FOUND, null);
        }

        if (action.getStatus() == AgentActionStatus.REJECTED) {
            return new RejectOutcome(RejectDecision.REJECTED, action);
        }

        if (action.getStatus() != AgentActionStatus.PENDING) {
            return new RejectOutcome(RejectDecision.CONFLICT, null);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        boolean expired = !now.isBefore(action.getExpiresAt().toInstant(ZoneOffset.UTC));
        AgentActionStatus newStatus = expired ? AgentActionStatus.EXPIRED : AgentActionStatus.REJECTED;
        LocalDateTime updatedAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        if (agentActionMapper.updatePendingStatus(id, userId, newStatus, updatedAt) != 1) {
            throw new IllegalStateException("已锁定的待确认操作未能更新");
        }

        action.setStatus(newStatus);
        action.setUpdatedAt(updatedAt);

        return new RejectOutcome(expired ? RejectDecision.EXPIRED_NOW : RejectDecision.REJECTED, action);
    }

    private AgentActionResponse toResponse(AgentAction action) {
        Instant expiresAt = action.getExpiresAt().toInstant(ZoneOffset.UTC);
        AgentActionStatus status = action.getStatus();

        if (status == AgentActionStatus.PENDING && !clock.instant().isBefore(expiresAt)) {
            status = AgentActionStatus.EXPIRED;
        }

        LocalDateTime confirmedAt = action.getConfirmedAt();
        AgentActionResult result = action.getResultJson() == null ? null
                : json.readValue(action.getResultJson(), AgentActionResult.class);
        AgentActionError error = action.getErrorCode() == null ? null
                : new AgentActionError(action.getErrorCode(), action.getErrorMessage());

        return new AgentActionResponse(
                action.getId(),
                action.getActionType(),
                action.getSessionId(),
                action.getTargetId(),
                status,
                expiresAt,
                confirmedAt == null ? null : confirmedAt.toInstant(ZoneOffset.UTC),
                action.getCreatedAt().toInstant(ZoneOffset.UTC),
                json.readValue(action.getSummaryJson(), AgentActionCard.class),
                result,
                error
        );
    }

    private static String canonicalActionId(String actionId) {
        if (actionId != null) {
            try {
                String canonical = UUID.fromString(actionId).toString();

                if (canonical.equalsIgnoreCase(actionId)) {
                    return canonical;
                }
            } catch (IllegalArgumentException ignored) {
                // 格式异常由统一业务响应返回
            }
        }

        throw new BusinessException(ErrorCode.BAD_REQUEST, "操作ID格式不正确");
    }

    private enum RejectDecision { NOT_FOUND, REJECTED, EXPIRED_NOW, CONFLICT }

    private record RejectOutcome(RejectDecision decision, AgentAction action) {
    }

    private enum ConfirmDecision { SNAPSHOT, NOT_FOUND, CONFLICT, EXPIRED_NOW, UNSUPPORTED_TYPE }

    private record ConfirmOutcome(ConfirmDecision decision, AgentAction action) {
    }
}
