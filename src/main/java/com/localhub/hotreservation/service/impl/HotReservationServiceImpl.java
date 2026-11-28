package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.*;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.dto.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.*;
import com.localhub.hotreservation.service.HotReservationCache.Admission;
import com.localhub.hotreservation.service.HotReservationCache.AdmissionStatus;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.Objects;

/** 请求阶段不写业务库，只有持久日志确认后才返回 ACCEPTED。 */
@Service
public class HotReservationServiceImpl implements HotReservationService {
    private final HotReservationProperties properties;
    private final HotReservationCache cache;
    private final HotReservationMapper mapper;
    private final HotCommandLog commandLog;

    public HotReservationServiceImpl(
            HotReservationProperties properties,
            HotReservationCache cache,
            HotReservationMapper mapper,
            HotCommandLog commandLog) {
        this.properties = properties;
        this.cache = cache;
        this.mapper = mapper;
        this.commandLog = commandLog;
    }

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
            // 先读取代次。切代发生在查重之后时，Lua 会拒绝旧代次的新登记。
            HotState state = mapper.selectState(id);
            HotResult previous = mapper.selectResult(id, request.requestId());
            if (previous != null) return previousResponse(previous, user, request);

            if (state == null || !state.acceptsUserCommands())
                throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "场次热点入口未就绪");

            Admission admission;
            try {
                admission = cache.admit(id, user, authVersion, request, state.phase().equals("READY"), state.generation());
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

    private HotCommandResponse publishAdmission(long id, long user, HotCommandRequest request, Admission admission) {
        HotCommand command = admission.command();
        if (command.userId() != user
                || command.type() != request.type()
                || !Objects.equals(command.targetId(), request.targetId()))
            throw new BusinessException(ErrorCode.CONFLICT, "申请号已绑定其他参数");

        if (admission.status() == AdmissionStatus.EXISTING) {
            if (cache.accepted(id, request.requestId()))
                return new HotCommandResponse(request.requestId(), "ACCEPTED", null, null);
            return unknown(request.requestId());
        }

        if (commandLog.publish(command)) {
            try {
                cache.markAccepted(command);
            } catch (DataAccessException ignored) {
                /* 日志确认已经生效；结果仍可从数据库查询。 */
            }

            return new HotCommandResponse(command.requestId(), "ACCEPTED", null, null);
        }

        try {
            cache.deferInitialPublish(command);
        } catch (DataAccessException ignored) {
            // 首次租约到期后，维护仍可领取。
        }
        return unknown(command.requestId());
    }

    private HotCommandResponse previousResponse(HotResult result, long user, HotCommandRequest request) {
        if (result.userId() != user || !result.commandType().equals(request.type().name())
                || !Objects.equals(result.targetId(), request.targetId()))
            throw new BusinessException(ErrorCode.CONFLICT, "申请号已绑定其他参数");
        return new HotCommandResponse(result.requestId(), result.status(), result.businessId(), result.reason());
    }

    private HotCommandResponse unknown(String requestId) {
        return new HotCommandResponse(requestId, "UNKNOWN", null, "发布结果待确认，请查询或使用同一申请号重试");
    }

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
            HotCommand command = cache.command(id, request);

            if (command != null) {
                if (command.userId() != user) throw new BusinessException(ErrorCode.NOT_FOUND);

                return new HotCommandResponse(
                        request, cache.accepted(id, request) ? "ACCEPTED" : "UNKNOWN", null, null);
            }
        } catch (DataAccessException unavailable) {
            return new HotCommandResponse(request, "RECOVERING", null, "申请结果恢复中");
        }
        // 日志可能已有请求而消费者尚未落库；不能把查不到解释为已经失败。
        return new HotCommandResponse(request, "UNKNOWN", null, "尚未找到结果，请使用原申请号重试");
    }
}
