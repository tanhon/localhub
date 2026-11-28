package com.localhub.reservation.service;

import com.localhub.reservation.dto.*;
import com.localhub.common.response.PageResponse;

/**
 * 预约业务接口，核心实现按学习步骤补充
 */
public interface ReservationService {
    /**
     * 分页查询当前用户的预约历史，包含已取消和已完成订单
     *
     * @param userId 当前用户ID，查询必须限制为该用户的数据
     * @param query 可选状态和分页条件
     * @return 总数、总页数及当前页记录，空页的记录为空列表
     */
    PageResponse<ReservationListItemResponse> listReservations(Long userId, ReservationQuery query);

    /**
     * 为当前用户预约一个场次，扣减名额与保存订单必须在同一事务内完成
     *
     * @param userId 当前用户ID
     * @param request 预约请求
     * @param authVersion 已验签令牌中的账号版本
     * @return 预约成功后的订单信息
     */
    ReservationResponse createReservation(Long userId, CreateReservationRequest request, String authVersion);

    /**
     * 为当前用户取消指定的预约订单
     *
     * @param userId 当前用户ID
     * @param reservationId 预约订单ID
     * @param authVersion 已验签令牌中的账号版本
     * @return 取消预约后的订单详情
     */
    ReservationResponse cancelReservation(Long userId, Long reservationId, String authVersion);

    /**
     * 查询本人的预约详情，包含已取消和已完成订单
     *
     * @param userId 当前用户ID
     * @param reservationId 预约订单ID
     * @return 预约详情
     */
    ReservationDetailResponse getReservationDetail(
            Long userId,
            Long reservationId
    );


}
