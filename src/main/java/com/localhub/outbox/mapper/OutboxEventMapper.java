package com.localhub.outbox.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxProcessingClaim;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.domain.OutboxPublishStatus;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Outbox事件的数据访问接口
 */
@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {


	/**
	 * 锁定并读取一条事件，必须在事务中调用
	 *
	 * @param eventId 事件ID
	 * @return 当前事件，不存在时为null
	 */
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	@Select("""
			SELECT
			    id,
			    event_type AS eventType,
			    dedup_key AS dedupkey,
			    payload,
			    status,
			    retry_count AS retryCount,
			    next_retry_at AS nextRetryAt,
			    last_error AS lastError,
			    processing_attempt_id AS processingAttemptId,
			    processing_lease_until AS processingLeaseUntil,
			    processed_at AS processedAt,
			    created_at AS createdAt,
			    updated_at AS updatedAt
			FROM outbox_event
			WHERE id = #{eventId}
				AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
			FOR UPDATE
			""")
	OutboxEvent selectByIdForUpdate(
			@Param("eventId") String eventId
	);


	/** 更新成功才取得本地处理权，到期领取由新的尝试标识接管。 */
	@Update("""
            UPDATE outbox_event
            SET processing_attempt_id = #{attemptId},
                processing_lease_until = #{leaseUntil}
            WHERE id = #{eventId}
                AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
                AND status = 'PENDING'
                AND next_retry_at <= #{now}
                AND (processing_lease_until IS NULL OR processing_lease_until <= #{now})
            """)
	int claimForProcessing(@Param("eventId") String eventId,
			@Param("attemptId") String attemptId,
			@Param("now") LocalDateTime now,
			@Param("leaseUntil") LocalDateTime leaseUntil);

	/** 本地通知和本次尝试的完成状态在同一事务提交。 */
	@Update("""
            UPDATE outbox_event
            SET status = 'DONE',
                processed_at = #{now},
                updated_at = #{now},
                last_error = NULL,
                processing_attempt_id = NULL,
                processing_lease_until = NULL
            WHERE id = #{claim.eventId}
                AND status = 'PENDING'
                AND processing_attempt_id = #{claim.attemptId}
            """)
	int markProcessingDone(@Param("claim") OutboxProcessingClaim claim, @Param("now") LocalDateTime now);

	/**
	 * 将 RabbitMQ 消费完成的候补分配事件标记为完成
	 *
	 * @param eventId 事件ID
	 * @param now     完成时间，按UTC标准
	 * @return 实际更新数量
	 */
	@Update("""
			UPDATE outbox_event
			SET
			    status = 'DONE',
			    processed_at = #{now},
			    updated_at = #{now},
			    last_error = NULL
			WHERE id = #{eventId}
			    AND status = 'PENDING'
			    AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
			""")
	int markDone(
			@Param("eventId") String eventId,
			@Param("now") LocalDateTime now
	);

	/**
	 * 更新仍处于待处理状态的事件失败信息
	 *
	 * @param event              包含本次失败结果的事件对象
	 * @param expectedRetryCount 更新前的失败次数
	 * @param attemptId 本次失败对应的领取标识
	 * @return 实际更新数量
	 */
	@Update("""
			UPDATE outbox_event
			SET
			    status = #{event.status.databaseValue},
			    retry_count = #{event.retryCount},
			    next_retry_at = #{event.nextRetryAt},
			    last_error = #{event.lastError},
			    processing_attempt_id = NULL,
			    processing_lease_until = NULL,
			    updated_at = #{event.updatedAt}
			WHERE id = #{event.id}
			    AND status = 'PENDING'
			    AND retry_count = #{expectedRetryCount}
			    AND processing_attempt_id = #{attemptId}
			""")
	int markFailure(
			@Param("event") OutboxEvent event,
			@Param("expectedRetryCount") int expectedRetryCount,
			@Param("attemptId") String attemptId
	);


	/**
	 * 查询当前允许处理的一批事件ID
	 *
	 * @param afterEventId 上一批最后一个事件的ID，null则表示从头查询
	 * @param now          本轮扫描时间，按UTC标准
	 * @param limit        本轮最多查询的数量
	 * @return 按ID升序排列的事件ID
	 */
	@Options(timeout = 2)
	@Select("""
			SELECT
			    id
			FROM outbox_event
			WHERE status = 'PENDING'
				AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
			    AND next_retry_at <= #{now}
			    AND (processing_lease_until IS NULL OR processing_lease_until <= #{now})
			    AND (
			        #{afterEventId} IS NULL
			        OR id > #{afterEventId}
			    )
			ORDER BY id
			LIMIT #{limit}
			""")
	List<String> selectPendingIds(
			@Param("afterEventId") String afterEventId,
			@Param("now") LocalDateTime now,
			@Param("limit") int limit
	);

	/**
	 * 统计指定状态的事件数量
	 *
	 * @param status 要查询的事件状态
	 * @return 符合条件的事件总数
	 */
	@Select("""
			SELECT
			    COUNT(*)
			FROM outbox_event
			WHERE status = #{status}
				  AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
			""")
	long countForAdmin(
			@Param("status") OutboxEventStatus status
	);


	/**
	 * 查询管理端事件排查信息，不加载原始payload
	 *
	 * @param status 要查询的事件状态
	 * @param offset 从零开始的查询偏移量
	 * @param limit  本页最多查询数量
	 * @return 当前页事件信息，仅包含查询列对应的字段
	 */
	@Select("""
			SELECT
			    id,
			    event_type AS eventType,
			    dedup_key AS dedupKey,
			    status,
			    retry_count AS retryCount,
			    last_error AS lastError,
			    next_retry_at AS nextRetryAt,
			    created_at AS createdAt,
			    updated_at AS updatedAt
			FROM outbox_event
			WHERE status = #{status}
				  AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED', 'RESERVATION_CONFIRMED')
			ORDER BY updated_at DESC, id DESC
			LIMIT #{offset}, #{limit}
			""")
	List<OutboxEvent> selectPageForAdmin(
			@Param("status") OutboxEventStatus status,
			@Param("offset") long offset,
			@Param("limit") int limit
	);

	/**
	 * 将仍处于DEAD状态的事件恢复为待处理，必须与人工重试记录同事务提交
	 *
	 * @param eventId 要恢复的事件ID
	 * @param now     本轮恢复时间，按UTC保存
	 * @return 实际更新数量，1表示恢复成功，0表示没有匹配的DEAD事件
	 */
	@Update("""
			UPDATE outbox_event
			SET
			    status = 'PENDING',
			    retry_count = 0,
			    next_retry_at = #{now},
			    processing_attempt_id = NULL,
			    processing_lease_until = NULL,
			    processed_at = NULL,
			    updated_at = #{now}
			WHERE id = #{eventId}
			    AND status = 'DEAD'
			""")
	int restoreDeadForRetry(
			@Param("eventId") String eventId,
			@Param("now") LocalDateTime now
	);

	/**
	 * 查询待发布或领取已到期的候选事件，不取得领取权
	 *
	 * @param eventType 本次扫描的事件类型
	 * @param now 当前扫描时间，按UTC传入
	 * @param limit 最多返回的事件数量
	 * @return 按可领取时间和ID排序的候选事件ID，实际领取仍需执行条件更新
	 */
	@Options(timeout = 2)
	@Select("""
			SELECT
				id
			FROM outbox_event
			WHERE event_type = #{eventType}
				AND status = 'PENDING'
				AND (
					(publish_status = 'READY' AND next_publish_at <= #{now})
					OR
					(publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
				)
			ORDER BY IF(publish_status = 'READY', next_publish_at, publish_lease_until),
			id
			LIMIT #{limit}
			""")
	List<String> selectPublishCandidateIds(
			@Param("eventType") OutboxEventType eventType,
			@Param("now") LocalDateTime now,
			@Param("limit") int limit
	);

	/** 按发布状态统计候补分配事件 */
	@Select("""
			SELECT COUNT(*)
			FROM outbox_event
			WHERE event_type = 'WAITLIST_CAPACITY_AVAILABLE'
			    AND status = 'PENDING'
			    AND publish_status = #{publishStatus}
			""")
	long countPublicationsForAdmin(@Param("publishStatus") OutboxPublishStatus publishStatus);

	/** 分页读取发布进度，不加载正文或领取标识 */
	@Select("""
			SELECT
			    id,
			    event_type AS eventType,
			    publish_status AS publishStatus,
			    publish_attempt_count AS publishAttemptCount,
			    publish_last_error AS publishLastError,
			    next_publish_at AS nextPublishAt,
			    updated_at AS updatedAt
			FROM outbox_event
			WHERE event_type = 'WAITLIST_CAPACITY_AVAILABLE'
			    AND status = 'PENDING'
			    AND publish_status = #{publishStatus}
			ORDER BY updated_at DESC, id DESC
			LIMIT #{offset}, #{limit}
			""")
	List<OutboxEvent> selectPublicationPageForAdmin(
			@Param("publishStatus") OutboxPublishStatus publishStatus,
			@Param("offset") long offset,
			@Param("limit") int limit
	);

	/** 锁定一条候补分配事件，供发布人工重发检查状态及保存旧值 */
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	@Select("""
			SELECT
			    id,
			    status,
			    payload,
			    publish_status AS publishStatus,
			    publish_attempt_count AS publishAttemptCount,
			    publish_last_error AS publishLastError
			FROM outbox_event
			WHERE id = #{eventId}
			    AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
			    AND publish_status IS NOT NULL
			FOR UPDATE
			""")
	OutboxEvent selectPublicationForUpdate(@Param("eventId") String eventId);

	/** 恢复发布额度，不改变事件 ID、正文或业务处理状态 */
	@Update("""
			UPDATE outbox_event
			SET publish_status = 'READY',
			    publish_attempt_count = 0,
			    next_publish_at = #{now},
			    publish_attempt_id = NULL,
			    publish_lease_until = NULL,
			    publish_last_error = NULL,
			    updated_at = #{now}
			WHERE id = #{eventId}
			    AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
			    AND status = 'PENDING'
			    AND publish_status = 'DEAD'
			""")
	int restoreDeadPublication(
			@Param("eventId") String eventId,
			@Param("now") LocalDateTime now
	);

	/**
	 * 在事件仍可领取时登记新尝试，调用方须在领取事务提交后再发送
	 *
	 * @param eventId 待领取的事件ID，接手时保持不变
	 * @param eventType 本次领取允许的事件类型
	 * @param attemptId 调用方为本次领取生成的新标识
	 * @param now 本次领取的判断时间，按UTC传入
	 * @param leaseUntil 领取截止时间，按UTC传入且晚于now
	 * @return 更新行数，1表示领到，0表示未满足领取条件
	 */
	@Update("""
        UPDATE outbox_event
        SET publish_status = 'PUBLISHING',
            publish_attempt_id = #{attemptId},
            publish_lease_until = #{leaseUntil},
            publish_attempt_count = publish_attempt_count + 1,
            next_publish_at = NULL,
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND status = 'PENDING'
          AND (
              (publish_status = 'READY' AND next_publish_at <= #{now})
              OR
              (publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
          )
        AND publish_attempt_count < #{maxAttempts}
        """)
	int tryClaimForPublish(
			@Param("eventId") String eventId,
			@Param("eventType") OutboxEventType eventType,
			@Param("attemptId") String attemptId,
			@Param("now") LocalDateTime now,
			@Param("leaseUntil") LocalDateTime leaseUntil,
			@Param("maxAttempts") int maxAttempts
	);

	/**
	 * 核对状态与领取标识后登记发布确认，不更新业务处理状态
	 *
	 *
	 * @param eventId 已发布的事件ID
	 * @param eventType 本次回写允许的事件类型
	 * @param attemptId 本次收到发布确认的尝试标识
	 * @param now 发布确认登记时间，按UTC传入
	 * @return 更新行数，1表示登记成功，0表示记录或领取归属不匹配
	 */
	@Update("""
        UPDATE outbox_event
        SET publish_status = 'CONFIRMED',
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            publish_last_error = NULL,
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND publish_status = 'PUBLISHING'
          AND publish_attempt_id = #{attemptId}
        """)
	int markPublishConfirmed(
			@Param("eventId") String eventId,
			@Param("eventType") OutboxEventType eventType,
			@Param("attemptId") String attemptId,
			@Param("now") LocalDateTime now
	);

	/**
	 * 仅记录当前尝试的失败，按已领取次数决定继续重试或停止
	 *
	 * @return 更新行数，0表示本次尝试已经不能回写
	 */
	@Update("""
        UPDATE outbox_event
            SET
            publish_status = IF(publish_attempt_count >= #{maxAttempts}, 'DEAD', 'READY'),
            next_publish_at = IF(publish_attempt_count >= #{maxAttempts}, NULL, #{nextPublishAt}),
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            publish_last_error = #{errorSummary},
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND status = 'PENDING'
          AND publish_status = 'PUBLISHING'
          AND publish_attempt_id = #{attemptId}
        """)
	int markPublishFailed(
			@Param("eventId") String eventId,
			@Param("eventType") OutboxEventType eventType,
			@Param("attemptId") String attemptId,
			@Param("maxAttempts") int maxAttempts,
			@Param("nextPublishAt") LocalDateTime nextPublishAt,
			@Param("errorSummary") String errorSummary,
			@Param("now") LocalDateTime now
	);

	/** 关闭当前领取的坏载荷，不再调度发布。 */
	@Update("""
        UPDATE outbox_event
        SET publish_status = 'DEAD',
            next_publish_at = NULL,
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            publish_last_error = 'InvalidWaitlistCapacityPayload',
            updated_at = #{now}
        WHERE id = #{claim.eventId}
          AND event_type = #{claim.eventType}
          AND status = 'PENDING'
          AND publish_status = 'PUBLISHING'
          AND publish_attempt_id = #{claim.attemptId}
        """)
	int markPublishDead(@Param("claim") OutboxPublicationClaim claim, @Param("now") LocalDateTime now);

	/** 将已经到期且次数耗尽的事件转为DEAD，不抢占仍有效的领取 */
	@Update("""
        UPDATE outbox_event
        SET publish_status = 'DEAD',
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            next_publish_at = NULL,
            publish_last_error = 'PublishAttemptLimitReached',
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND status = 'PENDING'
          AND publish_attempt_count >= #{maxAttempts}
          AND (
              (publish_status = 'READY' AND next_publish_at <= #{now})
              OR
              (publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
          )
        """)
	int markPublishExhausted(
			@Param("eventId") String eventId,
			@Param("eventType") OutboxEventType eventType,
			@Param("maxAttempts") int maxAttempts,
			@Param("now") LocalDateTime now
	);

}
