package com.localhub.hotreservation.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.service.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 用户申请接口和管理员暂停屏障接口；访问权限由安全配置分别限制。 */
@RestController
@Validated
public class HotReservationController {
    private final HotReservationService service;
    private final HotReservationLifecycle lifecycle;
    private final HotReservationMapper mapper;

    public HotReservationController(
            HotReservationService service,
            HotReservationLifecycle lifecycle,
            HotReservationMapper mapper) {
        this.service = service;
        this.lifecycle = lifecycle;
        this.mapper = mapper;
    }

    @GetMapping("/api/admin/hot-sessions")
    public ApiResponse<List<Long>> listHotspots() {
        return ApiResponse.success(lifecycle.hotspotSessionIds());
    }

    @PutMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> addHotspot(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(lifecycle.addHotspot(sessionId));
    }

    @DeleteMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> removeHotspot(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(lifecycle.removeHotspot(sessionId));
    }

    @PostMapping("/api/hot-sessions/{sessionId}/commands")
    public ResponseEntity<ApiResponse<HotCommandResponse>> submit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable @Positive long sessionId,
            @Valid @RequestBody HotCommandRequest request) {
        HotCommandResponse response =
                service.submit(sessionId, Long.parseLong(jwt.getSubject()),
                        Long.parseLong(jwt.getClaimAsString("auth_version")), request);

        int status =
                switch (response.status()) {
                    case "UNKNOWN" -> 503;
                    case "ACCEPTED" -> 202;
                    default -> 200;
                };

        ApiResponse<HotCommandResponse> body = status == 503
                ? new ApiResponse<>(503, "受理结果待确认，请保留原申请号", response)
                : ApiResponse.success(response);

        return ResponseEntity.status(status).body(body);
    }

    @GetMapping("/api/hot-sessions/{sessionId}/commands/{requestId}")
    public ApiResponse<HotCommandResponse> query(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable @Positive long sessionId,
            @PathVariable @Pattern(regexp = HotCommandRequest.REQUEST_ID_PATTERN) String requestId) {
        long user = Long.parseLong(jwt.getSubject());
        if (user <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        return ApiResponse.success(
                service.query(sessionId, user, requestId));
    }

    @PostMapping("/api/admin/hot-sessions/{sessionId}/pause")
    public ApiResponse<HotState> pause(@PathVariable @Positive long sessionId) {
        lifecycle.pause(sessionId);
        return ApiResponse.success(mapper.selectState(sessionId));
    }

    @PostMapping("/api/admin/hot-sessions/{sessionId}/resume")
    public ApiResponse<HotState> resume(@PathVariable @Positive long sessionId) {
        lifecycle.resume(sessionId);
        return ApiResponse.success(mapper.selectState(sessionId));
    }

    @GetMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> state(@PathVariable @Positive long sessionId) {
        HotState state = mapper.selectState(sessionId);
        if (state == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点运行状态不存在");
        return ApiResponse.success(state);
    }

    @GetMapping("/api/admin/hot-sessions/{sessionId}/publish-backlog")
    public ApiResponse<HotPublishBacklog> publishBacklog(
            @PathVariable @Positive long sessionId,
            @RequestParam(required = false)
            @Pattern(regexp = HotCommandRequest.REQUEST_ID_PATTERN)
            String requestId) {
        return ApiResponse.success(lifecycle.publishBacklog(sessionId, requestId));
    }
}
