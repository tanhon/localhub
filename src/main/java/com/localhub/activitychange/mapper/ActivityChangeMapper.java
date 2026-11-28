package com.localhub.activitychange.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.activitychange.domain.ActivityChange;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/** 活动变更记录及变更时接收人的查询接口 */
@Mapper
public interface ActivityChangeMapper extends BaseMapper<ActivityChange> {
    /**
     * 在调用方已锁定受影响场次后，固定本次有效参与者
     *
     * @param activityId 活动ID
     * @param sessionId 单场次变更的场次ID，活动级变更传null
     * @param now 已取得锁后的业务时间，使用项目业务时区
     * @return 去重后的接收人ID，过期但未清理的WAITING不计入
     */
    @Select("""
            SELECT
                user_id
            FROM (
                SELECT
                    r.user_id
                FROM reservation_order r
                JOIN activity_session s
                    ON s.id = r.session_id
                WHERE s.activity_id = #{activityId}
                    AND s.status = 'SCHEDULED'
                    AND s.end_time > #{now}
                    AND r.status = 'CONFIRMED'
                    AND (
                        #{sessionId} IS NULL
                        OR s.id = #{sessionId}
                    )
                UNION
                SELECT
                    w.user_id
                FROM waitlist_entry w
                JOIN activity_session s
                    ON s.id = w.session_id
                WHERE s.activity_id = #{activityId}
                    AND s.status = 'SCHEDULED'
                    AND w.status = 'WAITING'
                    AND s.booking_start_time <= #{now}
                    AND s.booking_end_time > #{now}
                    AND s.start_time > #{now}
                    AND (
                        #{sessionId} IS NULL
                        OR s.id = #{sessionId}
                    )
            ) recipients
            ORDER BY user_id
            """)
    List<Long> selectRecipients(
            @Param("activityId") Long activityId,
            @Param("sessionId") Long sessionId,
            @Param("now") LocalDateTime now
    );
}
