package com.localhub.hotreservation.mapper;

import com.localhub.hotreservation.domain.HotResult;
import com.localhub.hotreservation.domain.HotState;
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
    HotState selectState(@Param("sessionId") long sessionId);

    /** 在生命周期或消费事务内锁住场次控制行。 */
    HotState selectStateForUpdate(@Param("sessionId") long sessionId);

    List<Long> selectHotspotSessionIds();

    List<Long> selectMaintenanceSessionIds(@Param("retireBefore") LocalDateTime retireBefore);

    /** 首次建立控制记录，已有记录保留原代次和消费进度。 */
    @Insert("""
            INSERT INTO hot_session_control (session_id)
            VALUES (#{sessionId})
            ON DUPLICATE KEY
            UPDATE session_id = session_id
            """)
    void initializeState(@Param("sessionId") long sessionId);

    @Update("UPDATE hot_session_control SET phase = #{phase} WHERE session_id = #{sessionId}")
    void updatePhase(@Param("sessionId") long sessionId, @Param("phase") String phase);

    @Update("UPDATE hot_session_control SET phase = 'RETIRED' WHERE session_id = #{sessionId} AND phase = 'RETIRING'")
    void completeRetirement(@Param("sessionId") long sessionId);

    @Update("""
            UPDATE hot_session_control
            SET consumer_fence = consumer_fence + 1
            WHERE session_id = #{sessionId}
            """)
    void incrementConsumerFence(@Param("sessionId") long sessionId);

    @Update("""
            UPDATE hot_session_control
            SET processed_offset = #{offset}
            WHERE session_id = #{sessionId}
            """)
    void updateProcessedOffset(@Param("sessionId") long sessionId, @Param("offset") long offset);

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

    @Update("""
            UPDATE hot_session_control
            SET generation = generation + 1,
                consumer_fence = consumer_fence + 1,
                phase = 'INITIALIZING',
                barrier_id = NULL
            WHERE session_id = #{sessionId}
            """)
    void nextGeneration(@Param("sessionId") long sessionId);

    HotResult selectResult(@Param("sessionId") long sessionId, @Param("requestId") String requestId);

    void insertResult(@Param("result") HotResult result);

    List<HotResult> selectUnsyncedResults(@Param("sessionId") long sessionId);

    SyncQueueStatus selectSyncQueueStatus(@Param("sessionId") long sessionId);

    StoredRequestStatus selectStoredRequestStatus(@Param("sessionId") long sessionId,
                                                  @Param("requestId") String requestId);

    record SyncQueueStatus(long pendingCount, String oldestRequestId, Instant oldestCreatedAt) {}

    record StoredRequestStatus(boolean redisSynced, String status, String reason, long streamOffset, Instant createdAt) {}

    void markResultsSynced(
            @Param("sessionId") long sessionId, @Param("requestIds") List<String> requestIds);

    @Update("""
            UPDATE hot_command_result
            SET redis_synced = TRUE
            WHERE session_id = #{sessionId} AND redis_synced = FALSE AND generation <= #{generation}
            """)
    void finishResultsSync(@Param("sessionId") long sessionId, @Param("generation") long generation);

    @Update("""
            UPDATE hot_command_result r JOIN hot_session_control h ON h.session_id = r.session_id
            SET r.redis_synced = TRUE
            WHERE r.redis_synced = FALSE AND h.phase IN ('DISABLED', 'RETIRED') AND r.generation <= h.generation
            """)
    void finishInactiveResultsSync();
}
