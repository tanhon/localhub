package com.localhub.waitlist.mapper;

import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 保存候补消费者诊断信息，并提供死信归档分页查询 */
@Mapper
public interface WaitlistAllocationFailureMapper {

    /** 归档前保留最近一次失败；归档后不改写历史原因 */
    @Insert("""
            INSERT INTO waitlist_allocation_failure
                (failure_key, event_id, source_queue, failure_code, exception_type)
            VALUES (#{id}, #{eventId,jdbcType=VARCHAR}, #{sourceQueue}, #{code}, #{exceptionType})
            ON DUPLICATE KEY
                UPDATE
                event_id = COALESCE(event_id, #{eventId,jdbcType=VARCHAR}),
                failure_code = IF(dead_lettered_at IS NULL, #{code}, failure_code),
                exception_type = IF(dead_lettered_at IS NULL, #{exceptionType}, exception_type)
            """)
    void saveCause(
            @Param("id") String id,
            @Param("eventId") String eventId,
            @Param("sourceQueue") String sourceQueue,
            @Param("code") String code,
            @Param("exceptionType") String exceptionType
    );

    /** 同一条死信重投时不重复建档，也不覆盖首次归档时间和已捕获的原因 */
    @Insert("""
            INSERT INTO waitlist_allocation_failure
                (failure_key, event_id, source_queue, broker_reason, dead_lettered_at)
            VALUES (#{id}, #{eventId,jdbcType=VARCHAR}, #{sourceQueue,jdbcType=VARCHAR}, #{reason}, UTC_TIMESTAMP(3))
            ON DUPLICATE KEY
                UPDATE
                event_id = COALESCE(event_id, #{eventId,jdbcType=VARCHAR}),
                broker_reason = COALESCE(broker_reason, #{reason}),
                dead_lettered_at = COALESCE(dead_lettered_at, UTC_TIMESTAMP(3))
            """)
    void archive(
            @Param("id") String id,
            @Param("eventId") String eventId,
            @Param("sourceQueue") String sourceQueue,
            @Param("reason") String reason
    );

    /** 只统计确认已进入死信的记录 */
    long countArchived(@Param("eventId") String eventId);

    /** 读取可恢复的归档条数及最近一条归档原因。 */
    @Select("""
            SELECT COUNT(*) OVER () AS archivedCount,
                   failure_code AS failureCode, exception_type AS exceptionType, broker_reason AS brokerReason
            FROM waitlist_allocation_failure
            WHERE event_id = #{eventId} AND dead_lettered_at IS NOT NULL
                AND (failure_code IS NULL OR failure_code IN ('DATABASE_LOCK', 'PROCESSING_ERROR'))
            ORDER BY dead_lettered_at DESC, failure_key DESC
            LIMIT 1
            """)
    RecoverableArchive selectRecoverableArchive(@Param("eventId") String eventId);

    /** 计数和最近一条可恢复死信的诊断字段。 */
    record RecoverableArchive(int archivedCount, String failureCode, String exceptionType, String brokerReason) {
    }

    /** 按归档时间和失败记录主键稳定分页 */
    List<AdminWaitlistFailureResponse> listArchived(
            @Param("eventId") String eventId,
            @Param("offset") long offset,
            @Param("limit") int limit
    );
}
