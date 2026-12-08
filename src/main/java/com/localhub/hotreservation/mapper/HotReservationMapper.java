package com.localhub.hotreservation.mapper;

import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.AdminHotSessionSummary;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/** 热点场次控制记录与申请结果的数据访问接口。 */
@Mapper
public interface HotReservationMapper {
    /** 读取场次当前的持久控制行。场次尚未登记时返回 null。 */
    HotState selectState(@Param("sessionId") long sessionId);

    /** 在当前事务中锁住场次控制行并读到最新状态。生命周期或消费调用方先取得各自需要的前置锁。 */
    HotState selectStateForUpdate(@Param("sessionId") long sessionId);

    /** 按场次 ID 查询仍在持久热点名单上的场次，包含待预热场次。 */
    List<Long> selectHotspotSessionIds();

    /** 查询全部活跃或排空过渡中的热点场次摘要（含活动标题与场次余量）。 */
    List<AdminHotSessionSummary> selectHotSessionSummaries();

    /** 查询需要巡检的运转、排空和退役场次，并补入早于清理截止时间的停用场次。 */
    List<Long> selectMaintenanceSessionIds(@Param("retireBefore") LocalDateTime retireBefore);

    /** 首次建立控制记录，已有记录保留原代次和消费进度。 */
    @Insert("""
            INSERT INTO hot_session_control (session_id)
            VALUES (#{sessionId})
            ON DUPLICATE KEY
            UPDATE session_id = session_id
            """)
    void initializeState(@Param("sessionId") long sessionId);

    /** 在当前事务已锁定控制行后，写入新的持久阶段。 */
    @Update("UPDATE hot_session_control SET phase = #{phase} WHERE session_id = #{sessionId}")
    void updatePhase(@Param("sessionId") long sessionId, @Param("phase") String phase);

    /** 外部资源清理完成后，将仍处于 RETIRING 的控制行标为 RETIRED。 */
    @Update("UPDATE hot_session_control SET phase = 'RETIRED' WHERE session_id = #{sessionId} AND phase = 'RETIRING'")
    void completeRetirement(@Param("sessionId") long sessionId);

    /** 在控制行锁内递增消费者授权编号，使旧订阅失去提交资格。 */
    @Update("""
            UPDATE hot_session_control
            SET consumer_fence = consumer_fence + 1
            WHERE session_id = #{sessionId}
            """)
    void incrementConsumerFence(@Param("sessionId") long sessionId);

    /** 在消费事务中推进 MySQL 已处理偏移，由调用方保证消费者授权编号有效且位置递增。 */
    @Update("""
            UPDATE hot_session_control
            SET processed_offset = #{offset}
            WHERE session_id = #{sessionId}
            """)
    void updateProcessedOffset(@Param("sessionId") long sessionId, @Param("offset") long offset);

    /** 登记排空目标阶段、屏障申请号和最早投递时间，供维护发送、消费者校验。 */
    @Update("""
            UPDATE hot_session_control
            SET phase = #{phase},
                barrier_id = #{requestId},
                barrier_after = #{after}
            WHERE session_id = #{sessionId}
            """)
    void requestBarrier(
            @Param("sessionId") long sessionId,
            @Param("requestId") String requestId,
            @Param("after") long after,
            @Param("phase") String phase);

    /** 递增准入代次和消费者授权编号，清除旧屏障申请号并进入 INITIALIZING，保留已提交偏移。 */
    @Update("""
            UPDATE hot_session_control
            SET generation = generation + 1,
                consumer_fence = consumer_fence + 1,
                phase = 'INITIALIZING',
                barrier_id = NULL
            WHERE session_id = #{sessionId}
            """)
    void nextGeneration(@Param("sessionId") long sessionId);

    /** 按场次和申请号读取终态，没有结果时返回 null。供幂等消费及提交、查询使用。 */
    HotResult selectResult(@Param("sessionId") long sessionId, @Param("requestId") String requestId);

    /** 在消费事务内保存终态和余量快照，后续由维护将结果同步到 Redis。 */
    void insertResult(@Param("result") HotResult result);

    /** 按 Stream 偏移读取最多 256 条待结算结果，供维护按顺序同步。 */
    List<HotResult> selectUnsyncedResults(@Param("sessionId") long sessionId);

    /** 读取待结算总数及偏移最小的申请。队列为空时明细字段为 null。 */
    SyncQueueStatus selectSyncQueueStatus(@Param("sessionId") long sessionId);

    /** 读取单笔申请的持久结果和 Redis 同步标记。无持久结果时返回 null。 */
    StoredRequestStatus selectStoredRequestStatus(@Param("sessionId") long sessionId,
                                                  @Param("requestId") String requestId);

    /** 待结算结果的数量及队首申请。 */
    record SyncQueueStatus(long pendingCount, String oldestRequestId, Instant oldestCreatedAt) {}

    /** 请求进度诊断使用的持久结果摘要。 */
    record StoredRequestStatus(boolean redisSynced, String status, String reason, long streamOffset, Instant createdAt) {}

    /** 将已结算或已被新代次替代的结果标为已同步，申请号列表须非空。 */
    void markResultsSynced(
            @Param("sessionId") long sessionId, @Param("requestIds") List<String> requestIds);

    /** 资源清理后，收尾该场次给定代次及以前的待同步结果。 */
    @Update("""
            UPDATE hot_command_result
            SET redis_synced = TRUE
            WHERE session_id = #{sessionId} AND redis_synced = FALSE AND generation <= #{generation}
            """)
    void finishResultsSync(@Param("sessionId") long sessionId, @Param("generation") long generation);

    /** 批量收尾已停用或已退役场次的历史结果，供维护首次巡检使用。 */
    @Update("""
            UPDATE hot_command_result r JOIN hot_session_control h ON h.session_id = r.session_id
            SET r.redis_synced = TRUE
            WHERE r.redis_synced = FALSE AND h.phase IN ('DISABLED', 'RETIRED') AND r.generation <= h.generation
            """)
    void finishInactiveResultsSync();
}
