package com.localhub.agentaction.mapper;

import com.localhub.agentaction.domain.AgentAction;
import com.localhub.agentaction.domain.AgentActionStatus;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/** 读写用户自己的操作账本 */
@Mapper
public interface AgentActionMapper {
    String SELECT_ACTION = """
            SELECT id, user_id AS userId, prepare_request_id AS prepareRequestId,
                action_type AS actionType, session_id AS sessionId, target_id AS targetId,
                status, summary_json AS summaryJson, result_json AS resultJson,
                error_code AS errorCode, error_message AS errorMessage, hot_request_id AS hotRequestId,
                expires_at AS expiresAt, confirmed_at AS confirmedAt, created_at AS createdAt, updated_at AS updatedAt
            FROM agent_action
            """;

    /** 按用户的防重放键查找原操作 */
    @Select(SELECT_ACTION + "WHERE user_id = #{userId} AND prepare_request_id = #{prepareRequestId}")
    AgentAction selectByPrepareRequestId(@Param("userId") long userId,
                                         @Param("prepareRequestId") String prepareRequestId);

    /** 查询本人操作 */
    @Select(SELECT_ACTION + "WHERE id = #{id} AND user_id = #{userId}")
    AgentAction selectOwned(@Param("id") String id, @Param("userId") long userId);

    /** 从数据库锁定并读取本人操作的当前状态 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(SELECT_ACTION + "WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    AgentAction selectOwnedForUpdate(@Param("id") String id, @Param("userId") long userId);

    /** 保存待确认操作 */
    @Insert("""
            INSERT INTO agent_action
                (id, user_id, prepare_request_id, action_type, session_id, target_id,
                 status, summary_json, expires_at, created_at, updated_at)
            VALUES (#{id}, #{userId}, #{prepareRequestId}, #{actionType}, #{sessionId}, #{targetId},
                    #{status}, #{summaryJson}, #{expiresAt}, #{createdAt}, #{updatedAt})
            """)
    int insert(AgentAction action);

    /** 持有操作行锁后推进本人待确认操作的状态 */
    @Update("""
            UPDATE agent_action
            SET status = #{status}, updated_at = #{now}
            WHERE id = #{id} AND user_id = #{userId} AND status = 'PENDING'
            """)
    int updatePendingStatus(@Param("id") String id, @Param("userId") long userId,
                            @Param("status") AgentActionStatus status, @Param("now") LocalDateTime now);

    /** 保存待确认操作的成功结果 */
    @Update("""
            UPDATE agent_action
            SET status = 'SUCCEEDED', result_json = #{resultJson}, error_code = NULL, error_message = NULL,
                confirmed_at = #{confirmedAt}, updated_at = #{now}
            WHERE id = #{id} AND user_id = #{userId} AND status = 'PENDING'
            """)
    int markSucceeded(@Param("id") String id, @Param("userId") long userId,
                      @Param("resultJson") String resultJson, @Param("confirmedAt") LocalDateTime confirmedAt,
                      @Param("now") LocalDateTime now);

    /** 保存待确认操作的确定性业务失败 */
    @Update("""
            UPDATE agent_action
            SET status = 'FAILED', result_json = NULL, error_code = #{errorCode}, error_message = #{errorMessage},
                confirmed_at = #{confirmedAt}, updated_at = #{now}
            WHERE id = #{id} AND user_id = #{userId} AND status = 'PENDING'
            """)
    int markFailed(@Param("id") String id, @Param("userId") long userId,
                   @Param("errorCode") String errorCode, @Param("errorMessage") String errorMessage,
                   @Param("confirmedAt") LocalDateTime confirmedAt, @Param("now") LocalDateTime now);

    /** 提交热点申请前先保存确认时间和重试时复用的申请号 */
    @Update("""
            UPDATE agent_action
            SET hot_request_id = #{hotRequestId},
                status = 'EXECUTING',
                confirmed_at = #{now},
                updated_at = #{now}
            WHERE id = #{id}
              AND user_id = #{userId}
              AND status = 'PENDING'
              AND hot_request_id IS NULL
            """)
    int markExecutingHot(@Param("id") String id, @Param("userId") long userId,
                         @Param("hotRequestId") String hotRequestId, @Param("now") LocalDateTime now);

    /** 只更新同一申请号的未决操作，保留已写入的终态 */
    @Update("""
            UPDATE agent_action
            SET status = #{status},
                result_json = #{resultJson,jdbcType=VARCHAR},
                error_code = #{errorCode,jdbcType=VARCHAR},
                error_message = #{errorMessage,jdbcType=VARCHAR},
                updated_at = #{now}
            WHERE id = #{id}
                AND user_id = #{userId}
                AND hot_request_id = #{hotRequestId}
                AND status IN ('EXECUTING', 'UNKNOWN')
            """)
    int settleHotStatus(@Param("id") String id, @Param("userId") long userId,
                        @Param("hotRequestId") String hotRequestId, @Param("status") AgentActionStatus status,
                        @Param("resultJson") String resultJson, @Param("errorCode") String errorCode,
                        @Param("errorMessage") String errorMessage, @Param("now") LocalDateTime now);
}
