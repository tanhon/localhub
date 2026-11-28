package com.localhub.reservation.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * 预约请求，用户身份由服务端获取，每次固定预约一个名额
 *
 * @param sessionId 用户选择的场次ID
 */
public record CreateReservationRequest(
        @NotNull(message = "场次ID不能为空")
        @Positive(message = "场次ID必须大于0")
        Long sessionId
) {
}
