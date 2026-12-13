package com.localhub.ruledocument.mapper;

import com.localhub.ruledocument.domain.RuleState.*;
import org.apache.ibatis.annotations.*;

@Mapper
public interface RuleSyncMapper {
    String TASK = """
            SELECT task_id, sync_revision, base_revision, operation_type, document_id, target_version_id,
                status, snapshot_manifest_json, snapshot_sha256, index_profile, created_by, request_sha256,
                attempt_id, attempt_count, max_attempts,
                (status='PENDING' OR (status='RETRY_WAIT' AND next_retry_at<=NOW(3))
                  OR (status='RUNNING' AND lease_until<=NOW(3))) AS due,
                next_retry_at, lease_until, finished_at, error_code, ingest_summary_json, control_requests
            FROM rule_sync_task
            """;

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("SELECT current_revision,last_synced_revision,active_task_id FROM rule_sync_cursor WHERE id=1 FOR UPDATE")
    Cursor lockCursor();

    @Select(TASK + "WHERE task_id=#{id}")
    Task find(String id);

    @Select(TASK + "WHERE created_by=#{user} AND request_id=#{key}")
    Task receipt(long user, String key);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(TASK + "WHERE task_id=#{id} FOR UPDATE")
    Task lock(String id);

    @Select("""
            SELECT c.last_synced_revision,t.snapshot_sha256,t.index_profile FROM rule_sync_cursor c
            LEFT JOIN rule_sync_task t ON t.sync_revision=c.last_synced_revision AND t.status='SUCCEEDED'
            WHERE c.id=1
            """)
    Published published();

    @Select("SELECT snapshot_manifest_json FROM rule_sync_task WHERE sync_revision=#{revision} AND status='SUCCEEDED'")
    String manifest(long revision);

    @Select("SELECT point_manifest_json FROM rule_sync_task WHERE sync_revision=#{revision} AND status='SUCCEEDED'")
    String points(long revision);

    @Insert("""
            INSERT INTO rule_sync_task (task_id,sync_revision,base_revision,operation_type,document_id,
                target_version_id,status,snapshot_manifest_json,snapshot_sha256,index_profile,
                created_by,request_id,request_sha256,control_requests)
            VALUES (#{id},#{revision},#{base},#{op},#{documentId},#{target},'PENDING',#{manifest},
                    #{hash},#{profile},#{user},#{key},#{digest},JSON_OBJECT())
            """)
    int insert(String id, long revision, long base, Operation op, Long documentId, Long target,
               String manifest, String hash, String profile, long user, String key, String digest);

    @Update("""
            UPDATE rule_sync_cursor SET active_task_id=#{id},current_revision=#{revision}
            WHERE id=1 AND active_task_id IS NULL AND current_revision+1=#{revision}
            """)
    int start(String id, long revision);

    @Update("""
            UPDATE rule_sync_cursor SET last_synced_revision=current_revision,active_task_id=NULL
            WHERE id=1 AND active_task_id=#{id} AND current_revision=#{revision}
            """)
    int commitRevision(String id, long revision);

    @Update("UPDATE rule_sync_cursor SET active_task_id=NULL WHERE id=1 AND active_task_id=#{id}")
    int release(String id);

    @Update("""
            UPDATE rule_sync_task SET status='RUNNING',attempt_id=#{attempt},attempt_count=attempt_count+1,
                lease_until=TIMESTAMPADD(SECOND,120,NOW(3)),next_retry_at=NULL,error_code=NULL
            WHERE task_id=#{id} AND attempt_count<max_attempts AND
                (status='PENDING' OR (status='RETRY_WAIT' AND next_retry_at<=NOW(3))
                   OR (status='RUNNING' AND lease_until<=NOW(3)))
            """)
    int claim(String id, String attempt);

    String OWNER = " WHERE task_id=#{id} AND status='RUNNING' AND attempt_id=#{attempt} AND lease_until>NOW(3)";

    @Update("""
            UPDATE rule_sync_task SET status='SUCCEEDED',attempt_id=NULL,lease_until=NULL,finished_at=NOW(3),
                point_manifest_json=#{points},ingest_summary_json=#{summary}
            """ + OWNER)
    int succeed(String id, String attempt, String points, String summary);

    @Update("""
            UPDATE rule_sync_task SET status='RETRY_WAIT',attempt_id=NULL,lease_until=NULL,error_code=#{error},
                next_retry_at=TIMESTAMPADD(SECOND,#{delay},NOW(3))
            """ + OWNER + " AND attempt_count<max_attempts")
    int backoff(String id, String attempt, String error, int delay);

    @Update("""
            UPDATE rule_sync_task SET status='FAILED',attempt_id=NULL,lease_until=NULL,error_code=#{error},finished_at=NOW(3)
            """ + OWNER)
    int fail(String id, String attempt, String error);

    @Update("""
            UPDATE rule_sync_task SET status='FAILED',attempt_id=NULL,lease_until=NULL,
                error_code='LEASE_EXHAUSTED',finished_at=NOW(3)
            WHERE task_id=#{id} AND status='RUNNING' AND attempt_id=#{attempt}
              AND attempt_count=max_attempts AND lease_until<=NOW(3)
            """)
    int exhaust(String id, String attempt);

    @Update("""
            UPDATE rule_sync_task SET status='CANCELLED',next_retry_at=NULL,error_code=NULL,finished_at=NOW(3),
                control_requests=JSON_SET(control_requests,#{path},#{digest})
            WHERE task_id=#{id} AND status IN ('PENDING','RETRY_WAIT')
            """)
    int cancel(String id, String path, String digest);

    @Update("""
            UPDATE rule_sync_task SET status='PENDING',next_retry_at=NULL,error_code=NULL,
                control_requests=JSON_SET(control_requests,#{path},#{digest})
            WHERE task_id=#{id} AND status='RETRY_WAIT' AND attempt_count<max_attempts
            """)
    int retry(String id, String path, String digest);
}
