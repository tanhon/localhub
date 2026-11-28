package com.localhub.reservation.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.service.ReservationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证JWT身份下创建与取消预约的参数绑定、访问规则和统一响应
 *
 * <p>列表和详情测试已迁移到SecurityConfigurationTest，真实身份隔离由JwtReservationListIT验证
 */
@WebMvcTest(ReservationController.class)
@DisplayName("普通用户预约接口")
class ReservationControllerTest extends JwtMvcTestSupport {


    @MockitoBean
    private ReservationService reservationService;

    @Test
    @DisplayName("取消预约成功时返回订单状态和取消时间")
    void cancelReservation_shouldReturnCancelledOrder_whenEligible() throws Exception {
        LocalDateTime reservedAt = LocalDateTime.of(2026, 9, 19, 10, 0);
        LocalDateTime cancelledAt = reservedAt.plusHours(1);
        when(reservationService.cancelReservation(1L, 500L, "0"))
                .thenReturn(new ReservationResponse(
                        500L, 100L, ReservationStatus.CANCELLED, reservedAt, cancelledAt
                ));

        // 身份来自JWT，旧请求头即使声称是其他用户也不能覆盖身份
        mockMvc.perform(authenticatedPost("/api/reservations/500/cancel")
                        .header("X-User-Id", "999").param("userId", "888"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(500))
                .andExpect(jsonPath("$.data.sessionId").value(100))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.reservedAt").value("2026-09-19T10:00:00"))
                .andExpect(jsonPath("$.data.cancelledAt").value("2026-09-19T11:00:00"));

        verify(reservationService).cancelReservation(1L, 500L, "0");
    }

    @ParameterizedTest
    @CsvSource({
            "1, 0, 预约ID必须大于0",
            "1, -1, 预约ID必须大于0",
            "1, abc, 请求参数格式不正确",
            "1, 9223372036854775808, 请求参数格式不正确"
    })
    @DisplayName("取消参数非法时返回400且不调用业务方法")
    void cancelReservation_shouldRejectInvalidParameters(
            String userId, String reservationId, String message) throws Exception {
        mockMvc.perform(authenticatedPost("/api/reservations/{reservationId}/cancel", reservationId)
                        .header("X-User-Id", userId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(message))
                .andExpect(jsonPath("$.data").isEmpty());

        verifyNoInteractions(reservationService);
    }

    @Test
    @DisplayName("缺少Bearer令牌时由过滤链返回401，不调用业务方法")
    void cancelReservation_shouldReturnUnauthorized_whenBearerIsMissing()
            throws Exception {
        mockMvc.perform(post("/api/reservations/500/cancel").header("X-User-Id", "1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("请先登录"))
                .andExpect(jsonPath("$.data").isEmpty());

        verifyNoInteractions(reservationService);
    }

    @ParameterizedTest
    @CsvSource({
            "NOT_FOUND, 404, 预约订单不存在",
            "CONFLICT, 409, 当前预约状态不允许取消",
            "CONFLICT, 409, 已经超过预约取消时间",
            "CONFLICT, 409, 预约状态已变化，请刷新后重试",
            "CONFLICT, 409, 场次状态已变化，取消预约失败"
    })
    @DisplayName("取消预约业务异常返回对应HTTP状态和统一错误响应")
    void cancelReservation_shouldReturnBusinessError(
            ErrorCode errorCode, int httpStatus, String message) throws Exception {
        when(reservationService.cancelReservation(1L, 500L, "0"))
                .thenThrow(new BusinessException(errorCode, message));

        mockMvc.perform(authenticatedPost("/api/reservations/500/cancel")
                        .header("X-User-Id", "1"))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code").value(httpStatus))
                .andExpect(jsonPath("$.message").value(message))
                .andExpect(jsonPath("$.data").isEmpty());

        verify(reservationService).cancelReservation(1L, 500L, "0");
    }

    @Test
    @DisplayName("使用JWT身份创建预约，不接受请求头或JSON指定的用户身份")
    void createReservation_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(reservationService.createReservation(
                eq(1L),
                any(CreateReservationRequest.class),
                eq("0")
        )).thenReturn(new ReservationResponse(
                500L,
                100L,
                ReservationStatus.CONFIRMED,
                LocalDateTime.of(2026, 9, 19, 10, 0),
                null
        ));

        mockMvc.perform(authenticatedPost("/api/reservations")
                        .header("X-User-Id", "999").param("userId", "888")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": 100,
                                  "userId": 999
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(500))
                .andExpect(jsonPath("$.data.sessionId").value(100))
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));

        verify(reservationService).createReservation(
                eq(1L),
                any(CreateReservationRequest.class),
                eq("0")
        );
    }

    @Test
    @DisplayName("非法旧用户请求头不影响JWT身份")
    void createReservation_shouldIgnoreMalformedLegacyHeader()
            throws Exception {
        mockMvc.perform(authenticatedPost("/api/reservations")
                        .header("X-User-Id", "0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": 100
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(reservationService).createReservation(
                eq(1L),
                any(CreateReservationRequest.class),
                eq("0")
        );
    }

    @Test
    @DisplayName("场次ID不合法时返回400")
    void createReservation_shouldReturnBadRequest_whenSessionIdIsNotPositive()
            throws Exception {
        mockMvc.perform(authenticatedPost("/api/reservations")
                        .header("X-User-Id", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": 0
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("场次ID必须大于0"));

        verify(reservationService, never()).createReservation(
                eq(1L),
                any(CreateReservationRequest.class),
                eq("0")
        );
    }
}
