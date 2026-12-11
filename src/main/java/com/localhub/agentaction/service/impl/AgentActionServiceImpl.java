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
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.exception.HotAdmissionRejectedException;
import com.localhub.hotreservation.service.HotReservationService;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.mapper.ReservationOrderMapper;
import com.localhub.reservation.service.ReservationService;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistService;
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

/** 维护 Agent 操作账本及普通预约和申请候补的确认结果 */
@Service
public class AgentActionServiceImpl implements AgentActionService {
    private final AgentActionMapper agentActionMapper;
    private final ActivitySessionMapper activitySessionMapper;
    private final ActivityMapper activityMapper;
    private final VenueMapper venueMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final ReservationService reservationService;
    private final WaitlistService waitlistService;
    private final HotReservationService hotReservationService;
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
            WaitlistService waitlistService,
            HotReservationService hotReservationService,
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
        this.waitlistService = waitlistService;
        this.hotReservationService = hotReservationService;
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
        AgentAction action = requireOwnedAction(canonicalActionId(actionId), userId);
        if (!isHotInProgress(action) || action.getHotRequestId() == null) {
            return toResponse(action);
        }

        HotCommandResponse response;
        try {
            response = hotReservationService.query(action.getSessionId(), userId, action.getHotRequestId());
        } catch (RuntimeException unavailable) {
            return toResponse(action);
        }

        return switch (response.status()) {
            case "SUCCEEDED", "FAILED" -> settleHotResult(action, userId, response);
            case "UNKNOWN" -> toResponse(action, AgentActionStatus.UNKNOWN);
            case "ACCEPTED" -> toResponse(action, AgentActionStatus.EXECUTING);
            default -> toResponse(action);
        };
    }

    private AgentAction requireOwnedAction(String id, long userId) {
        AgentAction action = agentActionMapper.selectOwned(id, userId);
        if (action == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "操作记录不存在");
        }
        return action;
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

            // 预约或候补申请失败已回滚，重新锁定操作账本后才能判断是否写入失败结果
            outcome = writeTransaction.execute(status -> recordFailure(userId, id, authVersion, exception));
        }

        return switch (outcome.decision()) {
            case SNAPSHOT -> toResponse(outcome.action());
            case HOT_SUBMIT -> submitHot(outcome.action(), userId, Long.parseLong(authVersion));
            case NOT_FOUND -> throw new BusinessException(ErrorCode.NOT_FOUND, "操作记录不存在");
            case CONFLICT -> throw new BusinessException(ErrorCode.CONFLICT, "当前操作状态不允许确认");
            case EXPIRED_NOW -> throw new BusinessException(ErrorCode.CONFLICT, "操作已过期");
            case UNSUPPORTED_TYPE -> throw new BusinessException(ErrorCode.BAD_REQUEST, "当前版本暂不支持确认该操作类型");
        };
    }

    /**
     *  确认操作
     */
    private ConfirmOutcome confirmLocked(long userId, String id, String authVersion) {
        AgentAction action = agentActionMapper.selectOwnedForUpdate(id, userId);

        // 操作卡片不存在，或是已经记录但状态也记录过
        if (action == null || action.getStatus() != AgentActionStatus.PENDING) {
            accountWriteGuard.requireCurrent(userId, authVersion);
            if (isHotInProgress(action) && action.getHotRequestId() != null) {
                return new ConfirmOutcome(ConfirmDecision.HOT_SUBMIT, action);
            }
            return confirmNonPending(action);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        // 操作卡片已过期
        if (!now.isBefore(action.getExpiresAt().toInstant(ZoneOffset.UTC))) {
            accountWriteGuard.requireCurrent(userId, authVersion);

            if (agentActionMapper.updatePendingStatus(id, userId, AgentActionStatus.EXPIRED,
                    LocalDateTime.ofInstant(now, ZoneOffset.UTC)) != 1) {
                throw new IllegalStateException("已锁定的待确认操作未能更新");
            }

            return new ConfirmOutcome(ConfirmDecision.EXPIRED_NOW, null);
        }

        Long sessionId = action.getSessionId();
        if (activitySessionMapper.isHotSession(sessionId)) {
            return confirmHotLocked(action, userId, authVersion, now);
        }

        lockActivityAndSession(sessionId);
        if (activitySessionMapper.isHotSession(sessionId)) {
            return confirmHotLocked(action, userId, authVersion, now);
        }

        // 预约和候补服务都按活动、场次、账号的顺序加锁并复核账号版本
        AgentActionType type = action.getActionType();
        AgentActionResult result;

        if (type == AgentActionType.RESERVE) {
            ReservationResponse reservation = reservationService.createReservation(
                    userId, new CreateReservationRequest(action.getSessionId()), authVersion);

            result = new AgentActionResult(reservation.id(), null);
        } else if (type == AgentActionType.JOIN_WAITLIST) {
            WaitlistResponse waitlist = waitlistService.apply(
                    userId, new CreateWaitlistRequest(action.getSessionId()), authVersion);

            result = new AgentActionResult(null, waitlist.id());
        } else if (type == AgentActionType.CANCEL_RESERVATION) {
            if (action.getTargetId() == null) {
                accountWriteGuard.requireCurrent(userId, authVersion);
                throw new BusinessException(ErrorCode.CONFLICT, "取消预约缺少目标记录");
            }
            ReservationResponse cancelled = reservationService.cancelReservation(
                    userId, action.getTargetId(), authVersion);

            result = new AgentActionResult(cancelled.id(), null);
        } else if (type == AgentActionType.CANCEL_WAITLIST) {
            if (action.getTargetId() == null) {
                accountWriteGuard.requireCurrent(userId, authVersion);
                throw new BusinessException(ErrorCode.CONFLICT, "取消候补缺少目标记录");
            }
            WaitlistResponse cancelled = waitlistService.cancel(
                    userId, action.getTargetId(), authVersion);

            result = new AgentActionResult(null, cancelled.id());
        } else {
            accountWriteGuard.requireCurrent(userId, authVersion);

            return new ConfirmOutcome(ConfirmDecision.UNSUPPORTED_TYPE, null);
        }

        String resultJson = json.writeValueAsString(result);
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

    private void lockActivityAndSession(Long sessionId) {
        Long activityId = activitySessionMapper.selectActivityIdBySessionId(sessionId);
        if (activityId == null || activityId <= 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动场次不存在");
        }
        if (activityMapper.selectByIdForShare(activityId) == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        ActivitySession session = activitySessionMapper.selectBySessionIdForUpdate(sessionId);
        if (session == null || !activityId.equals(session.getActivityId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动场次不存在");
        }
    }

    private ConfirmOutcome confirmHotLocked(AgentAction action, long userId, String authVersion, Instant now) {
        accountWriteGuard.requireCurrent(userId, authVersion);
        String requestId = UUID.randomUUID().toString();
        LocalDateTime confirmedAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (agentActionMapper.markExecutingHot(action.getId(), userId, requestId, confirmedAt) != 1) {
            throw new IllegalStateException("已锁定的待确认操作未能保存热点申请号");
        }
        action.setHotRequestId(requestId);
        action.setStatus(AgentActionStatus.EXECUTING);
        action.setConfirmedAt(confirmedAt);
        action.setUpdatedAt(confirmedAt);
        return new ConfirmOutcome(ConfirmDecision.HOT_SUBMIT, action);
    }

    /** 确认事务提交后才发送命令，重试沿用账本中的申请号 */
    private AgentActionResponse submitHot(AgentAction action, long userId, long authVersion) {
        HotCommand.Kind kind = switch (action.getActionType()) {
            case RESERVE -> HotCommand.Kind.RESERVE;
            case JOIN_WAITLIST -> HotCommand.Kind.JOIN_WAITLIST;
            case CANCEL_RESERVATION -> HotCommand.Kind.CANCEL_RESERVATION;
            case CANCEL_WAITLIST -> HotCommand.Kind.LEAVE_WAITLIST;
        };
        HotCommandRequest request = new HotCommandRequest(action.getHotRequestId(), kind, action.getTargetId());
        HotCommandResponse response;
        try {
            response = hotReservationService.submit(action.getSessionId(), userId, authVersion, request);
        } catch (HotAdmissionRejectedException rejected) {
            // 本次未通过准入，同号的并发重试仍可能已受理。
            return settleHot(action, userId, AgentActionStatus.UNKNOWN, null, null, null);
        } catch (BusinessException exception) {
            ErrorCode code = exception.getErrorCode();
            if (code == ErrorCode.BAD_REQUEST || isDeterministicFailure(exception)) {
                return settleHot(action, userId, AgentActionStatus.FAILED, null, code.name(),
                        truncateErrorMessage(exception.getMessage(), code));
            }
            if (code.getCode() < 500) {
                throw exception;
            }
            return settleHot(action, userId, AgentActionStatus.UNKNOWN, null, null, null);
        } catch (RuntimeException unavailable) {
            return settleHot(action, userId, AgentActionStatus.UNKNOWN, null, null, null);
        }

        return switch (response.status()) {
            case "SUCCEEDED", "FAILED" -> settleHotResult(action, userId, response);
            case "ACCEPTED" -> settleHot(action, userId, AgentActionStatus.EXECUTING, null, null, null);
            default -> settleHot(action, userId, AgentActionStatus.UNKNOWN, null, null, null);
        };
    }

    private AgentActionResponse settleHotResult(AgentAction action, long userId, HotCommandResponse response) {
        if ("FAILED".equals(response.status())) {
            ErrorCode code = ErrorCode.CONFLICT;
            return settleHot(action, userId, AgentActionStatus.FAILED, null, code.name(),
                    truncateErrorMessage(response.reason(), code));
        }

        Long businessId = response.businessId();
        AgentActionResult result = switch (action.getActionType()) {
            case RESERVE, CANCEL_RESERVATION -> new AgentActionResult(businessId, null);
            case JOIN_WAITLIST, CANCEL_WAITLIST -> new AgentActionResult(null, businessId);
        };

        return settleHot(action, userId, AgentActionStatus.SUCCEEDED, json.writeValueAsString(result), null, null);
    }

    private AgentActionResponse settleHot(AgentAction action, long userId, AgentActionStatus status,
                                          String resultJson, String errorCode, String errorMessage) {
        AgentAction settled = writeTransaction.execute(transaction -> {
            LocalDateTime now = nowUtc();

            if (agentActionMapper.settleHotStatus(action.getId(), userId, action.getHotRequestId(), status,
                    resultJson, errorCode, errorMessage, now) == 0) {
                return requireOwnedAction(action.getId(), userId);
            }

            action.setStatus(status);
            action.setResultJson(resultJson);
            action.setErrorCode(errorCode);
            action.setErrorMessage(errorMessage);
            action.setUpdatedAt(now);

            return action;
        });
        return toResponse(settled);
    }

    private static boolean isHotInProgress(AgentAction action) {
        return action != null
                && (action.getStatus() == AgentActionStatus.EXECUTING || action.getStatus() == AgentActionStatus.UNKNOWN);
    }

    /**
     *  记录当前操作已失败
     */
    private ConfirmOutcome recordFailure(long userId, String id, String authVersion, BusinessException exception) {
        AgentAction action = agentActionMapper.selectOwnedForUpdate(id, userId);
        accountWriteGuard.requireCurrent(userId, authVersion);

        if (isHotInProgress(action)) {
            return new ConfirmOutcome(ConfirmDecision.SNAPSHOT, action);
        }
        if (action == null || action.getStatus() != AgentActionStatus.PENDING) {
            return confirmNonPending(action);
        }

        String errorCode = exception.getErrorCode().name();
        String errorMessage = truncateErrorMessage(exception.getMessage(), exception.getErrorCode());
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

    /**
     * 操作状态非PENDING时，按照实际状态分情况返回确认结果
     */
    private static ConfirmOutcome confirmNonPending(AgentAction action) {
        if (action == null) {
            return new ConfirmOutcome(ConfirmDecision.NOT_FOUND, null);
        }

        if (action.getStatus() == AgentActionStatus.SUCCEEDED || action.getStatus() == AgentActionStatus.FAILED) {
            return new ConfirmOutcome(ConfirmDecision.SNAPSHOT, action);
        }
        return new ConfirmOutcome(ConfirmDecision.CONFLICT, null);
    }

    /**
     *  是否是业务上的确认性失败，比如状态已经记录过或者活动场次根本不存在
     */
    private static boolean isDeterministicFailure(BusinessException exception) {
        ErrorCode code = exception.getErrorCode();

        return code == ErrorCode.CONFLICT || code == ErrorCode.NOT_FOUND;
    }

    /**
     *  截断错误信息，最长长度为255个字符
     */
    private static String truncateErrorMessage(String message, ErrorCode code) {
        if (message == null || message.isBlank()) {
            return code.getDefaultMessage();
        }

        int limit = 255;

        if (message.length() <= limit) {
            return message;
        }

        int end = Character.isHighSurrogate(message.charAt(limit - 1)) ? limit - 1 : limit; // Emoji 和部分生僻字占 2 个相邻的 char，防止只截断了一半

        return message.substring(0, end);
    }

    /**
     *  获取当前时间的毫秒时间戳，时区为UTC
     */
    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    /**
     *  校验操作类型
     */
    private static void validateActionType(PrepareAgentActionRequest request) {
        AgentActionType type = request.actionType();
        if (type == AgentActionType.RESERVE || type == AgentActionType.JOIN_WAITLIST) {
            if (request.targetId() != null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "目标记录ID与操作类型不匹配");
            }
            return;
        }
        if (type == AgentActionType.CANCEL_RESERVATION || type == AgentActionType.CANCEL_WAITLIST) {
            if (request.targetId() == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "取消操作必须提供目标记录ID");
            }
            return;
        }
        throw new BusinessException(ErrorCode.BAD_REQUEST, "当前版本暂不支持该操作类型");
    }

    /**
     * 对重复请求的回复
     */
    private AgentActionResponse replay(AgentAction action, PrepareAgentActionRequest request) {
        if (action.getActionType() != request.actionType()
                || !Objects.equals(action.getSessionId(), request.sessionId())
                || !Objects.equals(action.getTargetId(), request.targetId())) {
            throw new BusinessException(ErrorCode.CONFLICT, "重复的准备请求参数不一致");
        }

        return toResponse(action);
    }

    /**
     *  生成操作卡片
     */
    private AgentActionCard preflight(long userId, PrepareAgentActionRequest request) {
        Long sessionId = request.sessionId();
        ActivitySession session = activitySessionMapper.selectById(sessionId);

        if (session == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "活动场次不存在");
        }

        Activity activity = activityMapper.selectById(session.getActivityId());
        if (activity == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "活动尚未发布或已经取消");
        }

        LocalDateTime now = LocalDateTime.now(clock);
        AgentActionType type = request.actionType();

        if (type == AgentActionType.RESERVE || type == AgentActionType.JOIN_WAITLIST) {
            validateEligibility(activity, session, now);
        }

        boolean isHotSession = activitySessionMapper.isHotSession(sessionId);

        if (type == AgentActionType.CANCEL_RESERVATION) {
            preflightCancelReservation(userId, session, request.targetId(), now);

            if (isHotSession) {
                validateEligibility(activity, session, now);
            }
        } else if (type == AgentActionType.CANCEL_WAITLIST) {
            preflightCancelWaitlist(userId, session, request.targetId());
        } else {
            if (reservationOrderMapper.countConfirmedByUserIdAndSessionId(userId, sessionId) > 0) {
                throw new BusinessException(ErrorCode.CONFLICT, "你已经预约过该场次");
            }

            if (!isHotSession) {
                validateCapacityAndQueue(userId, type, session);
            }
        }

        String venueName = venueMapper.selectById(activity.getVenueId()).getName();

        return new AgentActionCard(
                activity.getId(),
                activity.getTitle(),
                venueName,
                session.getStartTime().atZone(clock.getZone()).toInstant(),
                session.getEndTime().atZone(clock.getZone()).toInstant(),
                session.getRemainingCapacity(),
                summarize(type, session.getRemainingCapacity(), isHotSession)
        );
    }

    /**
     *  热门场次取消预约的参数校验
     */
    private void preflightCancelReservation(long userId, ActivitySession session, long reservationId, LocalDateTime now) {
        ReservationOrder order = reservationOrderMapper.selectById(reservationId);

        if (order == null || !Objects.equals(order.getUserId(), userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "预约订单不存在");
        }

        if (!Objects.equals(order.getSessionId(), session.getId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "目标预约与场次不匹配");
        }

        if (order.getStatus() != ReservationStatus.CONFIRMED) {
            throw new BusinessException(ErrorCode.CONFLICT, "当前预约状态不允许取消");
        }

        if (session.getStatus() != ActivitySessionStatus.SCHEDULED) {
            throw new BusinessException(ErrorCode.CONFLICT, "活动场次状态已变化，暂时不能取消预约");
        }

        if (!now.isBefore(session.getBookingEndTime())) {
            throw new BusinessException(ErrorCode.CONFLICT, "已经超过预约取消时间");
        }
    }

    /**
     *  热门场次取消候补的参数校验
     */
    private void preflightCancelWaitlist(long userId, ActivitySession session, long entryId) {
        WaitlistEntry entry = waitlistEntryMapper.selectOwnedById(userId, entryId);

        if (entry == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "候补记录不存在");
        }

        if (!Objects.equals(entry.getSessionId(), session.getId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "目标候补与场次不匹配");
        }

        if (entry.getStatus() != WaitlistStatus.WAITING) {
            throw new BusinessException(ErrorCode.CONFLICT, "当前候补状态不允许取消");
        }
    }

    /**
     *  核查时间上的合法性
     */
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

    /**
     *  检查剩余名额和当前候补队列
     */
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

    /**
     *  根据剩余名额决定返回的提示内容
     */
    private String summarize(AgentActionType type, int remainingCapacity, boolean isHotSession) {
        if (isHotSession) {
            return switch (type) {
                case RESERVE -> "准备预约，该场次较热门、名额可能较少，确认后结果可能需要稍等片刻。";
                case JOIN_WAITLIST -> "准备加入候补，该场次较热门，确认后结果可能需要稍等片刻。";
                case CANCEL_RESERVATION -> "准备取消预约，确认后名额将释放，结果可能需要稍等片刻。";
                case CANCEL_WAITLIST -> "准备取消候补排队，确认后结果可能需要稍等片刻。";
            };
        }

        if (type == AgentActionType.CANCEL_RESERVATION) {
            return "准备取消预约，确认后名额将释放。";
        }

        if (type == AgentActionType.CANCEL_WAITLIST) {
            return "准备取消候补排队。";
        }

        if (type == AgentActionType.JOIN_WAITLIST) {
            return "准备加入候补。";
        }

        if (remainingCapacity <= lowCapacityThreshold) {
            return "准备预约，当前名额较少，请及时确认。";
        }

        return "准备预约。";
    }

    /**
     *  配置新的操作
     */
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

    /**
     *  拒绝操作
     */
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

    /**
     *  包装成操作响应类
     */
    private AgentActionResponse toResponse(AgentAction action) {
        return toResponse(action, action.getStatus());
    }

    private AgentActionResponse toResponse(AgentAction action, AgentActionStatus status) {
        Instant expiresAt = action.getExpiresAt().toInstant(ZoneOffset.UTC);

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

    /**
     * 规范化操作ID，严格校验标准 36 位 UUID 格式以及统一规范化成标准小写字符串
     */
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

    private enum ConfirmDecision { SNAPSHOT, HOT_SUBMIT, NOT_FOUND, CONFLICT, EXPIRED_NOW, UNSUPPORTED_TYPE }

    private record ConfirmOutcome(ConfirmDecision decision, AgentAction action) {
    }
}
