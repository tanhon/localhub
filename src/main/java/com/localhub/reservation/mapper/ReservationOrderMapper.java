package com.localhub.reservation.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.reservation.domain.ReservationOrder;
import com.localhub.reservation.dto.ReservationQuery;
import com.localhub.reservation.mapper.model.ReservationDetailRow;
import com.localhub.reservation.mapper.model.ReservationListRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 预约订单数据访问接口
 */
@Mapper
public interface ReservationOrderMapper extends BaseMapper<ReservationOrder> {

    /** 取消流程在活动锁和场次锁之后，重新读取本人的最新订单状态 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                user_id AS userId,
                session_id AS sessionId,
                status,
                reserved_at AS reservedAt,
                cancelled_at AS cancelledAt,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM reservation_order
            WHERE id = #{orderId}
                AND user_id = #{userId}
                AND session_id = #{sessionId}
            FOR UPDATE
            """)
    ReservationOrder selectOwnedByIdForUpdate(
            @Param("userId") Long userId,
            @Param("orderId") Long orderId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 统计当前用户符合状态条件的订单数量，供分页计算总页数
     *
     * @param userId 当前用户ID
     * @param query  状态和分页条件，状态为空时统计全部状态
     * @return 符合条件的订单总数
     */
    long countForUser(
            @Param("userId") Long userId,
            @Param("query") ReservationQuery query
    );

    /**
     * 查询当前页订单及活动、场馆、场次的展示信息
     *
     * @param userId 当前用户ID
     * @param query  状态条件及每页数量
     * @param offset 从零开始的数据库查询偏移量
     * @return 当前页的联表查询结果
     */
    List<ReservationListRow> selectPageForUser(
            @Param("userId") Long userId,
            @Param("query") ReservationQuery query,
            @Param("offset") long offset
    );

    /**
     * 统计用户对指定场次的有效预约数量
     *
     * @param userId    用户ID
     * @param sessionId 场次ID
     * @return 状态为已确认的预约数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM reservation_order
            WHERE user_id = #{userId}
                AND session_id = #{sessionId}
                AND status = 'CONFIRMED'
            """)
    long countConfirmedByUserIdAndSessionId(
            @Param("userId") Long userId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 统计指定场次的全部预约记录数量
     *
     * @param sessionId 场次ID
     * @return 预约记录数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM reservation_order
            WHERE session_id = #{sessionId}
            """)
    long countBySessionId(@Param("sessionId") Long sessionId);

    /**
     * 统计指定活动全部场次的预约记录数量
     *
     * @param activityId 活动ID
     * @return 预约记录数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM reservation_order ro
            INNER JOIN activity_session s
                ON s.id = ro.session_id
            WHERE s.activity_id = #{activityId}
            """)
    long countByActivityId(@Param("activityId") Long activityId);

    /**
     * 统计指定场次的有效预约数量
     *
     * @param sessionId 场次ID
     * @return 状态为已确认的预约数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM reservation_order
            WHERE session_id = #{sessionId}
                AND status = 'CONFIRMED'
            """)
    long countConfirmedBySessionId(@Param("sessionId") Long sessionId);

    /**
     * 统计活动未来正常场次中的有效预约数量
     *
     * @param activityId 活动ID
     * @param now        当前时间
     * @return 状态为已确认的预约数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM reservation_order ro
            INNER JOIN activity_session s
                ON s.id = ro.session_id
            WHERE s.activity_id = #{activityId}
                AND s.status = 'SCHEDULED'
                AND s.start_time > #{now}
                AND ro.status = 'CONFIRMED'
            """)
    long countConfirmedForFutureScheduledSessions(
            @Param("activityId") Long activityId,
            @Param("now") LocalDateTime now
    );

    /**
     * 条件取消当前用户对指定场次的有效预约
     *
     * <p>仅当订单仍为 {@code CONFIRMED} 时才更新状态和取消时间
     *
     * @param orderId   预约订单ID
     * @param userId    当前用户ID
     * @param sessionId 订单所属场次ID
     * @param now       本次取消时间
     * @return 取消成功时为1，订单不存在、归属不符或状态已变化时为0
     */
    @Update("""
            UPDATE reservation_order
            SET
                status = 'CANCELLED',
                cancelled_at = #{now},
                updated_at = #{now}
            WHERE id = #{orderId}
                AND user_id = #{userId}
                AND session_id = #{sessionId}
                AND status = 'CONFIRMED'
            """)
    int cancelConfirmed(
            @Param("orderId") Long orderId,
            @Param("userId") Long userId,
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /**
     * 查询当前用户拥有的预约详情，保留所有预约状态的历史记录
     *
     * @param userId        当前用户ID
     * @param reservationId 预约订单ID
     * @return 本人的预约详情，不存在或不属于本人时为null
     */
    ReservationDetailRow selectDetailForUser(
            @Param("userId") Long userId,
            @Param("reservationId") Long reservationId
    );


}
