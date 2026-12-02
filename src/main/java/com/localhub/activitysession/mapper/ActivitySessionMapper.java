package com.localhub.activitysession.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 活动场次数据访问接口
 */
@Mapper
public interface ActivitySessionMapper extends BaseMapper<ActivitySession> {
    /** 读取当前持久模式，避免同一 SqlSession 复用取得场次锁前的查询结果。 */
    @Select("SELECT COUNT(*) > 0 FROM hot_session_control WHERE session_id=#{id} AND phase NOT IN ('PENDING','DISABLED','RETIRED')")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    boolean isHotSession(@Param("id") Long id);

    /** 管理员只可编辑已排空并暂停的热点场次。调用者必须先持有活动锁。 */
    @Select("""
        SELECT COUNT(*) > 0 FROM hot_session_control h JOIN activity_session s ON s.id=h.session_id
        WHERE s.activity_id=#{activityId} AND h.phase NOT IN ('PENDING','PAUSED','DISABLED','RETIRED')
        """)
    boolean hasRunningHotSession(@Param("activityId") Long activityId);

    /** 同步用户入口在场次锁内调用，避免与首次切换并发。 */
    default void requireSynchronousSession(Long id) {
        if (isHotSession(id)) throw new BusinessException(
                ErrorCode.CONFLICT, "该场次已启用热点模式，请使用热点申请接口");
    }

    /** 管理员先暂停并等待日志屏障完成，再修改活动与场次。 */
    default void requireHotSessionsPaused(Long activityId) {
        if (hasRunningHotSession(activityId)) throw new BusinessException(
                ErrorCode.CONFLICT, "请先暂停并排空该活动的热点场次，再修改或取消");
    }
    /** 持有活动排他锁后读取稳定的场次集合，不额外取得场次范围锁 */
    @Select("""
            SELECT
                id,
                activity_id AS activityId,
                start_time AS startTime,
                end_time AS endTime,
                booking_start_time AS bookingStartTime,
                booking_end_time AS bookingEndTime,
                location_detail AS locationDetail,
                capacity,
                remaining_capacity AS remainingCapacity,
                status,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM activity_session
            WHERE activity_id = #{activityId}
            ORDER BY id
            """)
    List<ActivitySession> selectAllByActivityId(@Param("activityId") Long activityId);

    /** 只定位活动，不锁场次；取得活动锁后必须重新锁定场次并核验归属 */
    @Select("""
            SELECT
                activity_id
            FROM activity_session
            WHERE id = #{sessionId}
            """)
    Long selectActivityIdBySessionId(@Param("sessionId") Long sessionId);

    /** 换场馆时只更新仍正常安排的场次位置，不能覆盖容量或状态 */
    @Update("""
            UPDATE activity_session
            SET
                location_detail = #{location},
                updated_at = #{now}
            WHERE id = #{id}
                AND activity_id = #{activityId}
                AND status = 'SCHEDULED'
            """)
    int updateLocationForRelocation(
            @Param("activityId") Long activityId,
            @Param("id") Long id,
            @Param("location") String location,
            @Param("now") LocalDateTime now
    );

    /**
     * 删除指定活动的全部场次
     *
     * @param activityId 活动ID
     * @return 删除行数
     */
    @Delete("""
            DELETE FROM activity_session
            WHERE activity_id = #{activityId}
            """)
    int deleteByActivityId(@Param("activityId") Long activityId);

    /**
     * 持有活动共享锁并确认草稿状态后，物理删除指定场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 删除行数
     */
    @Delete("""
            DELETE FROM activity_session
            WHERE id = #{sessionId}
                AND activity_id = #{activityId}
            """)
    int deleteDraftSession(
            @Param("activityId") Long activityId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 统计活动可以用于发布的未来场次数量
     *
     * @param activityId 活动ID
     * @param now 当前时间
     * @return 可发布场次数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM activity_session
            WHERE activity_id = #{activityId}
                AND status = 'SCHEDULED'
                AND start_time > #{now}
                AND booking_end_time > #{now}
            """)
    long countPublishableByActivityId(
            @Param("activityId") Long activityId,
            @Param("now") LocalDateTime now
    );

    /**
     * 统计活动尚未开始的正常场次数量
     *
     * @param activityId 活动ID
     * @param now 当前时间
     * @return 可取消的场次数量
     */
    @Select("""
            SELECT
                COUNT(*)
            FROM activity_session
            WHERE activity_id = #{activityId}
                AND status = 'SCHEDULED'
                AND start_time > #{now}
            """)
    long countFutureScheduledByActivityId(
            @Param("activityId") Long activityId,
            @Param("now") LocalDateTime now
    );

    /**
     * 批量取消活动尚未开始的正常场次
     *
     * @param activityId 活动ID
     * @param now 当前时间
     * @param updatedAt 更新时间
     * @return 更新行数
     */
    @Update("""
            UPDATE activity_session
            SET
                status = 'CANCELLED',
                updated_at = #{updatedAt}
            WHERE activity_id = #{activityId}
                AND status = 'SCHEDULED'
                AND start_time > #{now}
            """)
    int cancelFutureScheduledByActivityId(
            @Param("activityId") Long activityId,
            @Param("now") LocalDateTime now,
            @Param("updatedAt") LocalDateTime updatedAt
    );

    /**
     * 活动共享锁下确认活动已发布，再在场次仍可预约且有名额时原子扣减
     *
     * @param sessionId 场次ID
     * @param now 当前时间
     * @return 扣减成功时为1，条件不满足时为0
     */
    @Update("""
            UPDATE activity_session s
            SET
                remaining_capacity = remaining_capacity - 1,
                updated_at = #{now}
            WHERE s.id = #{sessionId}
                AND s.status = 'SCHEDULED'
                AND s.start_time > #{now}
                AND s.booking_start_time <= #{now}
                AND s.booking_end_time > #{now}
                AND s.remaining_capacity > 0
            """)
    int decrementRemainingCapacity(
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /** 热点命令按受理时间校验资格后，在已锁定的场次行上扣减一个名额。 */
    @Update("""
            UPDATE activity_session
            SET remaining_capacity = remaining_capacity - 1
            WHERE id = #{sessionId} AND remaining_capacity > 0
            """)
    int decrementRemainingCapacityForHotCommand(@Param("sessionId") Long sessionId);

    /** 热点取消命令更新订单后，在同一个场次事务中释放一个名额。 */
    @Update("""
            UPDATE activity_session
            SET remaining_capacity = remaining_capacity + 1
            WHERE id = #{sessionId} AND remaining_capacity < capacity
            """)
    int incrementRemainingCapacityForHotCommand(@Param("sessionId") Long sessionId);

    /** 读取本事务扣减、释放或回滚到保存点之后的实际余量。 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("SELECT remaining_capacity FROM activity_session WHERE id = #{sessionId}")
    int selectRemainingCapacity(@Param("sessionId") Long sessionId);

    /**
     * 活动共享锁下确认活动已发布，再原子取得场次取消资格
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @param now 当前时间
     * @return 成功进入取消中状态时为1，条件不满足时为0
     */
    @Update("""
            UPDATE activity_session s
            SET
                s.status = 'CANCELLING',
                s.updated_at = #{now}
            WHERE s.id = #{sessionId}
                AND s.activity_id = #{activityId}
                AND s.status = 'SCHEDULED'
                AND s.start_time > #{now}
            """)
    int startCancellation(
            @Param("activityId") Long activityId,
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /**
     * 将已经进入取消流程的场次标记为已取消
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @param now 当前时间
     * @return 成功完成状态转换时为1，条件不满足时为0
     */
    @Update("""
            UPDATE activity_session
            SET
                status = 'CANCELLED',
                updated_at = #{now}
            WHERE id = #{sessionId}
                AND activity_id = #{activityId}
                AND status = 'CANCELLING'
            """)
    int completeCancellation(
            @Param("activityId") Long activityId,
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );

    /**
     * 查询并锁定指定活动下的场次
     *
     * <p>该方法必须在事务中调用，行锁会一直持有到事务提交或回滚
     * 必须先取得所属活动锁，用于协调场次修改、预约扣减和候补处理
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 匹配的场次，不存在或归属不符时为null
     */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                activity_id AS activityId,
                start_time AS startTime,
                end_time AS endTime,
                booking_start_time AS bookingStartTime,
                booking_end_time AS bookingEndTime,
                location_detail AS locationDetail,
                capacity,
                remaining_capacity AS remainingCapacity,
                status,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM activity_session
            WHERE id = #{sessionId}
                AND activity_id = #{activityId}
            FOR UPDATE
            """)
    ActivitySession selectByIdForUpdate(
            @Param("activityId") Long activityId,
            @Param("sessionId") Long sessionId
    );

    /**
     * 仅在场次仍为正常安排状态时更新可编辑资料
     *
     * @param session 包含最新可编辑资料的场次实体
     * @param capacityChanged 是否确实修改容量，未修改时不能回写容量和库存
     * @return 更新成功时为1，场次不存在、归属不符或状态已变化时为0
     */
    int updateScheduledSession(
            @Param("session") ActivitySession session,
            @Param("capacityChanged") boolean capacityChanged
    );

    /**
     * 根据场次ID查询并锁定场次记录
     *
     * <p>该方法必须在事务中调用，行锁会一直持有到事务提交或回滚
     * <p>必须先取得活动锁，用于协调取消预约、名额释放和候补转正
     *
     * @param sessionId 场次ID
     * @return 匹配并已被当前事务锁定的场次，不存在时为null
     */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                activity_id AS activityId,
                start_time AS startTime,
                end_time AS endTime,
                booking_start_time AS bookingStartTime,
                booking_end_time AS bookingEndTime,
                capacity,
                remaining_capacity AS remainingCapacity,
                status
            FROM activity_session
            WHERE id = #{sessionId}
            FOR UPDATE
            """)
    ActivitySession selectBySessionIdForUpdate(
            @Param("sessionId") Long sessionId
    );

    /**
     * 在场次仍可取消且剩余名额未达到容量上限时原子恢复一个名额
     *
     * <p>该方法用于取消预约后没有候补用户承接名额的情况
     * <p>应在锁定场次行的同一事务中调用
     *
     * @param sessionId 需要恢复名额的场次ID
     * @param now 本次名额恢复时间
     * @return 恢复成功时为1，场次状态、开始时间或容量条件不满足时为0
     */
    @Update("""
            UPDATE activity_session
            SET
                remaining_capacity = remaining_capacity + 1,
                updated_at = #{now}
            WHERE id = #{sessionId}
                AND status = 'SCHEDULED'
                AND start_time > #{now}
                AND remaining_capacity < capacity
            """)
    int incrementRemainingCapacity(
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );
}
