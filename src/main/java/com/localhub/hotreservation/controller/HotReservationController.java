package com.localhub.hotreservation.controller;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.ApiResponse;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotCommandResponse;
import com.localhub.hotreservation.service.HotReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 用户提交热点申请和查询本人结果的入口
 */
@RestController
@Validated
public class HotReservationController {
    private final HotReservationService service;

    public HotReservationController(HotReservationService service) {
        this.service = service;
    }

    /** 从 JWT 提取用户和认证版本。发布确认返回 202，结果待核实返回 503，已知终态返回 200。 */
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

    /** 按场次和原申请号查询本人结果。用户身份取自 JWT。 */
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
}
