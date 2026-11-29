package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.*;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.dto.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotAdmissionCache;
import com.localhub.hotreservation.service.HotAdmissionCache.Admission;
import com.localhub.hotreservation.service.HotAdmissionCache.AdmissionStatus;
import com.localhub.hotreservation.service.HotPublishQueueCache;
import com.localhub.hotreservation.service.HotReservationService;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * 请求阶段不写业务库，只有持久日志确认后才返回 ACCEPTED
 */
@Service
public class HotReservationServiceImpl implements HotReservationService {
    private final HotReservationProperties properties;
    private final HotAdmissionCache admissionCache;
    private final HotPublishQueueCache publishQueue;
    private final HotReservationMapper mapper;
    private final HotCommandLog commandLog;

    public HotReservationServiceImpl(
            HotReservationProperties properties,
            HotAdmissionCache admissionCache,
            HotPublishQueueCache publishQueue,
            HotReservationMapper mapper,
            HotCommandLog commandLog) {
        this.properties = properties;
        this.admissionCache = admissionCache;
        this.publishQueue = publishQueue;
        this.mapper = mapper;
        this.commandLog = commandLog;
    }

    /**
     * 登记申请并尝试持久发布
     */
    @Override
    public HotCommandResponse submit(long id, long user, long authVersion, HotCommandRequest request) {
        if (user <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);

        if (!properties.isEnabled())
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "热点入口未启用");

        if (request == null
                || request.type() == null
                || !HotCommandRequest.validRequestId(request.requestId())
                || request.type() == HotCommand.Kind.MAINTAIN
                || request.type() == HotCommand.Kind.BARRIER)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法热点命令");

        // 是否取消候补或取消预约
        boolean needsTarget =
                request.type() == HotCommand.Kind.LEAVE_WAITLIST
                        || request.type() == HotCommand.Kind.CANCEL_RESERVATION;

        // 请求是否需要业务目标以及申请是否携带了关联的业务目标
        if (needsTarget == (request.targetId() == null)
                || (request.targetId() != null && request.targetId() <= 0))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "目标记录ID与命令类型不匹配");

        for (int attempt = 0; attempt < 2; attempt++) {
            // 先读取代次；若查重之后发生代次切换，Lua 会拒绝旧代次的新登记。
            HotState state = mapper.selectState(id);
            HotResult previous = mapper.selectResult(id, request.requestId());

            if (previous != null) return previousResponse(previous, user, request);

            if (state == null || !state.phase().acceptsUserCommands())
                throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "场次热点入口未就绪");

            Admission admission;

            try {
                admission = admissionCache.admit(id, user, authVersion, request, state.phase() == HotSessionPhase.READY, state.generation());
            } catch (DataAccessException unavailable) {
                throw new BusinessException(
                        ErrorCode.SERVICE_UNAVAILABLE, "热点额度暂不可用，请保留原申请号重试", unavailable);
            }

            if (admission.status() == AdmissionStatus.GENERATION_CHANGED) continue;

            if (admission.status() == AdmissionStatus.SETTLED) {
                HotResult settled = mapper.selectResult(id, request.requestId());

                return settled == null ? unknown(request.requestId()) : previousResponse(settled, user, request);
            }

            return publishAdmission(id, user, request, admission);
        }

        return unknown(request.requestId());
    }

    /**
     * 先核对缓存原申请的用户、命令和业务记录，再按准入结果处理发布。
     * 已有申请只读确认标记。新申请确认不明时保留预占，将补发交给持久队列。
     */
    private HotCommandResponse publishAdmission(long id, long user, HotCommandRequest request, Admission admission) {
        HotCommand command = admission.command();

        if (command.userId() != user
                || command.type() != request.type()
                || !Objects.equals(command.targetId(), request.targetId()))
            throw new BusinessException(ErrorCode.CONFLICT, "申请号已绑定其他参数");

        if (admission.status() == AdmissionStatus.EXISTING) {
            if (admissionCache.accepted(id, request.requestId()))
                return new HotCommandResponse(request.requestId(), "ACCEPTED", null, null);
            return unknown(request.requestId());
        }

        if (commandLog.publish(command)) {
            try {
                publishQueue.markAccepted(command);
            } catch (DataAccessException ignored) {
                /* 日志确认已经生效；结果仍可从数据库查询。 */
            }

            return new HotCommandResponse(command.requestId(), "ACCEPTED", null, null);
        }

        try {
            publishQueue.deferInitialPublish(command);
        } catch (DataAccessException ignored) {
            // 首次发送独占期到期后，维护任务仍可领取补发。
        }

        return unknown(command.requestId());
    }

    /** 返回持久终态前核对用户、命令和目标。相同申请号与原参数不符时抛出冲突。 */
    private HotCommandResponse previousResponse(HotResult result, long user, HotCommandRequest request) {
        if (result.userId() != user || !result.commandType().equals(request.type().name())
                || !Objects.equals(result.targetId(), request.targetId()))
            throw new BusinessException(ErrorCode.CONFLICT, "申请号已绑定其他参数");

        return new HotCommandResponse(result.requestId(), result.status(), result.businessId(), result.reason());
    }

    /** 告知客户端保留原申请号，等待发布确认或查询已落库结果。 */
    private HotCommandResponse unknown(String requestId) {
        return new HotCommandResponse(requestId, "UNKNOWN", null, "发布结果待确认，请查询或使用同一申请号重试");
    }

    /** 按申请号返回本人的最新结果。 */
    @Override
    public HotCommandResponse query(long id, long user, String request) {
        if (user <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);

        if (!HotCommandRequest.validRequestId(request))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法热点申请号");

        HotResult result = mapper.selectResult(id, request);

        if (result != null) {
            if (result.userId() != user) throw new BusinessException(ErrorCode.NOT_FOUND);

            return new HotCommandResponse(
                    request, result.status(), result.businessId(), result.reason());
        }

        try {
            HotCommand command = admissionCache.command(id, request);

            if (command != null) {
                if (command.userId() != user) throw new BusinessException(ErrorCode.NOT_FOUND);

                return new HotCommandResponse(
                        request, admissionCache.accepted(id, request) ? "ACCEPTED" : "UNKNOWN", null, null);
            }
        } catch (DataAccessException unavailable) {
            return new HotCommandResponse(request, "RECOVERING", null, "申请结果恢复中");
        }
        // 日志可能已有请求而消费者尚未落库；不能把查不到解释为已经失败。
        return new HotCommandResponse(request, "UNKNOWN", null, "尚未找到结果，请使用原申请号重试");
    }
}
