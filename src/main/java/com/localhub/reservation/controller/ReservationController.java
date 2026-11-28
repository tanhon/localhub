package com.localhub.reservation.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.reservation.dto.*;
import com.localhub.reservation.service.ReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 普通用户预约接口，用户身份统一取自Spring Security验证后的JWT
 */
@RestController
@RequestMapping("/api/reservations")
@Validated
public class ReservationController {

    private final ReservationService reservationService;

    public ReservationController(ReservationService reservationService) {
        this.reservationService = reservationService;
    }

    /**
     * 查询当前用户的预约历史
     *
     * @param jwt   Spring Security认证通过后的JWT身份信息
     * @param query 状态筛选与分页参数
     * @return 当前用户的预约分页结果
     */
    @GetMapping
    public ApiResponse<PageResponse<ReservationListItemResponse>> listReservations(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @ModelAttribute ReservationQuery query
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(reservationService.listReservations(userId, query));
    }

    /**
     * 为当前用户预约一个活动场次
     *
     * @param jwt     Spring Security认证通过后的JWT身份信息
     * @param request 预约请求
     * @return 统一预约结果
     */
    @PostMapping
    public ApiResponse<ReservationResponse> createReservation(
            @AuthenticationPrincipal Jwt jwt,

            @Valid
            @RequestBody
            CreateReservationRequest request
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(
                reservationService.createReservation(userId, request, jwt.getClaimAsString("auth_version"))
        );
    }

    /**
     * 为当前用户取消预约订单
     *
     * @param jwt           Spring Security认证通过后的JWT身份信息
     * @param reservationId 预约订单ID
     * @return 取消预约结果
     */
    @PostMapping("/{reservationId}/cancel")
    public ApiResponse<ReservationResponse> cancelReservation(
            @AuthenticationPrincipal Jwt jwt,

            @Positive(message = "预约ID必须大于0")
            @PathVariable Long reservationId
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(
                reservationService.cancelReservation(userId, reservationId, jwt.getClaimAsString("auth_version"))
        );
    }

    /**
     * 查询当前已认证用户的预约详情
     *
     * @param jwt           Spring Security认证通过后的JWT身份信息
     * @param reservationId 预约订单ID
     * @return 当前用户的预约详情
     */
    @GetMapping("/{reservationId}")
    public ApiResponse<ReservationDetailResponse> getReservationDetail(
            @AuthenticationPrincipal Jwt jwt,

            @Positive(message = "预约订单ID必须大于0")
            @PathVariable
            Long reservationId
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return ApiResponse.success(
                reservationService.getReservationDetail(userId, reservationId)
        );
    }

}
