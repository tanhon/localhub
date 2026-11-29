package com.localhub.outbox.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

/** 对当前待处理和失败记录取快照，查询预算与候选扫描一致。 */
@Mapper
public interface OutboxTaskStatusMapper {

    String SNAPSHOT = """
            SELECT COUNT(CASE WHEN state <> 'DEAD' THEN 1 END) AS pendingCount,
                   COUNT(CASE WHEN eligible_at <= #{now} THEN 1 END) AS dueCount,
                   MIN(CASE WHEN eligible_at <= #{now} THEN created_at END) AS oldestDueCreatedAt,
                   COUNT(CASE WHEN state = 'DEAD' THEN 1 END) AS deadCount,
                   COUNT(CASE WHEN state = 'DEAD' AND updated_at >= #{recentSince} THEN 1 END) AS recentDeadCount,
                   MIN(CASE WHEN state <> 'DEAD' THEN created_at END) AS oldestPendingCreatedAt,
                   SUBSTRING_INDEX(MIN(CASE WHEN state <> 'DEAD'
                       THEN CONCAT(DATE_FORMAT(created_at, '%Y%m%d%H%i%s%f'), '|', id) END), '|', -1) AS oldestPendingEventId,
                   COUNT(CASE WHEN retrying THEN 1 END) AS retryingCount,
                   MIN(CASE WHEN retrying THEN id END) AS retryingEventId,
                   MIN(CASE WHEN state = 'DEAD' THEN id END) AS deadEventId
            FROM (
            """;

    @Options(timeout = 2)
    @Select(SNAPSHOT + """
            SELECT id, status AS state, created_at, updated_at,
                   (status = 'PENDING' AND retry_count > 0) AS retrying,
                   CASE WHEN status = 'PENDING'
                        THEN GREATEST(next_retry_at, COALESCE(processing_lease_until, next_retry_at))
                   END AS eligible_at
            FROM outbox_event
            WHERE status IN ('PENDING', 'DEAD')
              AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
            ) active_events
            """)
    Snapshot selectNotificationStatus(@Param("now") LocalDateTime now,
                                      @Param("recentSince") LocalDateTime recentSince);

    @Options(timeout = 2)
    @Select(SNAPSHOT + """
            SELECT id, publish_status AS state, created_at, updated_at,
                   ((publish_status = 'READY' AND publish_attempt_count > 0)
                     OR (publish_status = 'PUBLISHING' AND publish_attempt_count > 1)) AS retrying,
                   CASE publish_status WHEN 'READY' THEN next_publish_at
                                       WHEN 'PUBLISHING' THEN publish_lease_until
                   END AS eligible_at
            FROM outbox_event
            WHERE publish_status IN ('READY', 'PUBLISHING', 'DEAD')
              AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
              AND status = 'PENDING'
            ) active_events
            """)
    Snapshot selectPublicationStatus(@Param("now") LocalDateTime now,
                                     @Param("recentSince") LocalDateTime recentSince);

    /** 已确认且未完成时，updated_at 记录发布确认回写时间。仅扫描仍待处理的业务事件。 */
    @Options(timeout = 2)
    @Select("""
            SELECT COUNT(*) OVER () AS pendingCount, id AS oldestEventId, updated_at AS oldestConfirmedAt
            FROM outbox_event FORCE INDEX (idx_outbox_event_pending)
            WHERE status = 'PENDING'
              AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
              AND publish_status = 'CONFIRMED'
            ORDER BY updated_at, id
            LIMIT 1
            """)
    ConsumptionSnapshot selectConsumptionStatus();

    record Snapshot(long pendingCount, long dueCount, LocalDateTime oldestDueCreatedAt,
                    long deadCount, long recentDeadCount, LocalDateTime oldestPendingCreatedAt,
                    String oldestPendingEventId, long retryingCount, String retryingEventId, String deadEventId) {
    }

    record ConsumptionSnapshot(long pendingCount, String oldestEventId, LocalDateTime oldestConfirmedAt) {
    }
}
