package com.localhub.waitlist.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.waitlist.domain.WaitlistEntry;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.mapper.model.WaitlistListRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 候补记录数据访问接口
 */
@Mapper
public interface WaitlistEntryMapper extends BaseMapper<WaitlistEntry> {

    String FAIL_WAITING = """
            UPDATE waitlist_entry
            SET
                status = 'FAILED',
                failure_reason = #{reason},
                processed_at = #{now},
                updated_at = #{now}
            WHERE session_id = #{sessionId}
                AND status = 'WAITING'
            """;

    String EXPIRE_WAITING = """
            UPDATE waitlist_entry
            SET
                status = 'EXPIRED',
                processed_at = #{now},
                updated_at = #{now},
                failure_reason = NULL
            WHERE session_id = #{sessionId}
                AND status = 'WAITING'
            """;

    /**
     * 分批发现需处理的场次，只作扫描线索，处理前仍需锁定场次复核
     *
     * @param afterSessionId 上批最后一个场次ID，首批为0
     * @param now            本轮扫描时间
     * @param batchSize      每批最多处理的场次数量
     * @return 按ID升序且去重的场次ID
     */
    @Select("""
            SELECT
                DISTINCT w.session_id
            FROM waitlist_entry w
            INNER JOIN activity_session s
                ON s.id = w.session_id
            INNER JOIN activity a
                ON a.id = s.activity_id
            WHERE w.status = 'WAITING'
                AND w.session_id > #{afterSessionId}
                AND NOT EXISTS (
                    SELECT 1 FROM hot_session_control h
                    WHERE h.session_id = s.id AND h.phase NOT IN ('PENDING', 'DISABLED', 'RETIRED')
                )
                AND (
                    a.status = 'CANCELLED'
                    OR s.status = 'CANCELLED'
                    OR (
                        a.status = 'PUBLISHED'
                        AND s.status = 'SCHEDULED'
                        AND (
                            s.booking_end_time <= #{now}
                            OR s.start_time <= #{now}
                        )
                    )
                )
            ORDER BY w.session_id
            LIMIT #{batchSize}
            """)
    List<Long> selectSessionIdsNeedingSettlement(
            @Param("afterSessionId") long afterSessionId,
            @Param("now") LocalDateTime now,
            @Param("batchSize") int batchSize
    );

    /**
     * 在已锁定场次的事务中将等待记录标记为失效，不修改容量
     *
     * @param sessionId 已确认截止的场次ID
     * @param now       本次处理时间
     * @return 更新行数，终态记录不受影响
     */
    @Update(EXPIRE_WAITING)
    int expireWaitingBySessionId(
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /**
     * 在已锁定场次的事务中结束不可继续的候补，失败原因由业务服务确定
     *
     * @param sessionId 已确认取消的场次ID
     * @param reason    确定的业务失败原因，不能为空
     * @param now       本次处理时间
     * @return 更新行数，终态记录不受影响
     */
    @Update(FAIL_WAITING)
    int failWaitingBySessionId(
            @Param("sessionId") Long sessionId,
            @Param("reason") String reason,
            @Param("now") LocalDateTime now
    );

    /** 普通场次只更新一个批次，按候补队列顺序选择记录。 */
    @Update(EXPIRE_WAITING + " ORDER BY joined_at, id LIMIT #{limit}")
    int expireWaitingBatch(
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now,
            @Param("limit") int limit
    );

    /** 普通场次只更新一个批次，按候补队列顺序选择记录。 */
    @Update(FAIL_WAITING + " ORDER BY joined_at, id LIMIT #{limit}")
    int failWaitingBatch(
            @Param("sessionId") Long sessionId,
            @Param("reason") String reason,
            @Param("now") LocalDateTime now,
            @Param("limit") int limit
    );

    /**
     * 统计当前用户符合状态条件的候补总数
     *
     * @param userId 当前用户ID
     * @param query  状态与分页条件
     * @return 符合条件的总数
     */
    long countForUser(
            @Param("userId") Long userId,
            @Param("query") WaitlistQuery query
    );

    /**
     * 分页查询候补及关联活动展示信息
     *
     * @param userId 当前用户ID
     * @param query  状态与每页数量
     * @param offset 从零开始的查询偏移量
     * @return 当前页记录
     */
    List<WaitlistListRow> selectPageForUser(
            @Param("userId") Long userId,
            @Param("query") WaitlistQuery query,
            @Param("offset") long offset
    );

    /**
     * 按用户归属查询候补，避免把他人的记录带入取消流程
     *
     * @param userId  当前用户ID
     * @param entryId 候补ID
     * @return 当前用户的候补记录，不存在或不属于用户时为空
     */
    @Select("""
            SELECT
                id,
                user_id,
                session_id,
                reservation_order_id,
                status,
                joined_at,
                processed_at,
                failure_reason,
                created_at,
                updated_at
            FROM waitlist_entry
            WHERE id = #{entryId}
                AND user_id = #{userId}
            """)
    WaitlistEntry selectOwnedById(
            @Param("userId") Long userId,
            @Param("entryId") Long entryId
    );

    /** 在活动锁和场次锁之后重新读取本人的候补，不能沿用等锁前的状态 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                user_id AS userId,
                session_id AS sessionId,
                reservation_order_id AS reservationOrderId,
                status,
                joined_at AS joinedAt,
                processed_at AS processedAt,
                failure_reason AS failureReason,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM waitlist_entry
            WHERE id = #{entryId}
                AND user_id = #{userId}
                AND session_id = #{sessionId}
            FOR UPDATE
            """)
    WaitlistEntry selectOwnedByIdForUpdate(
            @Param("userId") Long userId,
            @Param("entryId") Long entryId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 只取消仍处于WAITING的本人记录，不修改场次名额
     *
     * <p>先锁定场次行再调用，和后续转正流程保持一致的加锁顺序
     *
     * @param userId    当前用户ID
     * @param entryId   候补ID
     * @param sessionId 所属场次ID
     * @param now       本次取消时间
     * @return 成功为1，归属或状态已经变化时为0
     */
    @Update("""
            UPDATE waitlist_entry
            SET
                status = 'CANCELLED',
                processed_at = #{now},
                updated_at = #{now}
            WHERE id = #{entryId}
                AND user_id = #{userId}
                AND session_id = #{sessionId}
                AND status = 'WAITING'
            """)
    int cancelWaiting(
            @Param("userId") Long userId,
            @Param("entryId") Long entryId,
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /**
     * 检查用户是否已在指定场次排队，终态记录不影响再次申请
     *
     * @param userId    当前用户ID
     * @param sessionId 场次ID
     * @return 用户正在候补的记录数
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM waitlist_entry
            WHERE user_id = #{userId}
                AND session_id = #{sessionId}
                AND status = 'WAITING'
            """)
    long countWaitingByUserIdAndSessionId(
            @Param("userId") Long userId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 统计指定场次的全部候补记录数量
     *
     * @param sessionId 场次ID
     * @return 候补记录数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM waitlist_entry
            WHERE session_id = #{sessionId}
            """)
    long countBySessionId(@Param("sessionId") Long sessionId);

    /**
     * 统计指定活动全部场次的候补记录数量
     *
     * @param activityId 活动ID
     * @return 候补记录数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM waitlist_entry w
            INNER JOIN activity_session s
                ON s.id = w.session_id
            WHERE s.activity_id = #{activityId}
            """)
    long countByActivityId(@Param("activityId") Long activityId);

    /**
     * 统计指定场次正在候补的人数
     *
     * @param sessionId 场次ID
     * @return 正在候补的人数
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM waitlist_entry
            WHERE session_id = #{sessionId}
                AND status = 'WAITING'
            """)
    long countWaitingBySessionId(@Param("sessionId") Long sessionId);

    /**
     * 统计活动未来正常场次中的候补人数
     *
     * @param activityId 活动ID
     * @param now        当前时间
     * @return 正在候补的人数
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM waitlist_entry w
            INNER JOIN activity_session s
                ON s.id = w.session_id
            WHERE s.activity_id = #{activityId}
                AND s.status = 'SCHEDULED'
                AND s.start_time > #{now}
                AND w.status = 'WAITING'
            """)
    long countWaitingForFutureScheduledSessions(
            @Param("activityId") Long activityId,
            @Param("now") LocalDateTime now
    );

    /**
     * 查询并锁定最早加入的等待记录
     *
     * @param sessionId 已锁定的场次ID
     * @return 队首候补，没有等待记录时返回null
     */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                user_id,
                session_id,
                reservation_order_id,
                status,
                joined_at,
                processed_at,
                failure_reason,
                created_at,
                updated_at
            FROM waitlist_entry
            WHERE session_id = #{sessionId}
                AND status = 'WAITING'
            ORDER BY joined_at, id
            LIMIT 1
            FOR UPDATE
            """)
    WaitlistEntry selectFirstWaitingForUpdate(
            @Param("sessionId") Long sessionId
    );

    /** 结束已锁定且仍在等待的无效队首。 */
    @Update("""
            UPDATE waitlist_entry
            SET status = 'FAILED', failure_reason = #{reason}, processed_at = #{now}, updated_at = #{now}
            WHERE id = #{entryId} AND session_id = #{sessionId} AND status = 'WAITING'
            """)
    void markFailed(@Param("entryId") Long entryId, @Param("sessionId") Long sessionId,
                    @Param("reason") String reason, @Param("now") LocalDateTime now);

    /**
     * 将仍在等待的候补关联到正式预约中
     *
     * @param entryId   候补ID
     * @param sessionId 场次ID
     * @param orderId   新生成的预约订单ID
     * @param now       本次处理时间
     * @return 更新成功为1，记录状态已变化时为0
     */
    @Update("""
            UPDATE waitlist_entry
            SET
                status = 'SUCCESS',
                reservation_order_id = #{orderId},
                processed_at = #{now},
                updated_at = #{now},
                failure_reason = NULL
            WHERE id = #{entryId}
                AND session_id = #{sessionId}
                AND status = 'WAITING'
            """)
    int markSuccess(
            @Param("entryId") Long entryId,
            @Param("sessionId") Long sessionId,
            @Param("orderId") Long orderId,
            @Param("now") LocalDateTime now
    );

    /**
     * 分批查找可能需要分配名额的场次，仅提供候选ID
     *
     * <p>这里不加锁，真正转正时仍由allocateOne在事务和场次锁内复核
     *
     * @param afterSessionId 上一批最后一个场次ID，首次传0
     * @param now            本轮扫描时间
     * @param limit          本批最多查询的场次数量
     * @return 按场次ID升序排列的候选场次ID
     */
    @Select("""
            SELECT
                s.id
            FROM activity_session s
            INNER JOIN activity a
                ON a.id = s.activity_id
            WHERE s.id > #{afterSessionId}
                AND a.status = 'PUBLISHED'
                AND s.status = 'SCHEDULED'
                AND s.booking_start_time <= #{now}
                AND s.booking_end_time > #{now}
                AND s.start_time > #{now}
                AND s.remaining_capacity > 0
                AND NOT EXISTS (
                    SELECT 1 FROM hot_session_control h
                    WHERE h.session_id = s.id AND h.phase NOT IN ('PENDING', 'DISABLED', 'RETIRED')
                )
                AND EXISTS (
                    SELECT
                        1
                    FROM waitlist_entry w
                    WHERE w.session_id = s.id
                        AND w.status = 'WAITING'
                )
            ORDER BY s.id
            LIMIT #{limit}
            """)
    List<Long> selectSessionIdsForAllocation(
            @Param("afterSessionId") long afterSessionId,
            @Param("now") LocalDateTime now,
            @Param("limit") int limit
    );


}
