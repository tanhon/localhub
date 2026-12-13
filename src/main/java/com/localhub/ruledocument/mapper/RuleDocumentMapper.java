package com.localhub.ruledocument.mapper;

import com.localhub.ruledocument.domain.RuleState.*;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface RuleDocumentMapper {
    String HEAD = """
            SELECT id, doc_id, title, status, active_version_id, latest_version_no, updated_at
            FROM rule_document
            """;
    String VERSION = """
            SELECT id, document_id, version_no, title, content_sha256, chunk_count,
                   OCTET_LENGTH(markdown_content) AS byte_count, status, rollback_from_version_no,
                   created_by, created_at FROM rule_document_version
            """;

    @Select("SELECT COUNT(*) FROM rule_document")
    long count();

    @Select(HEAD + "WHERE doc_id=#{docId}")
    Head find(String docId);

    @Select(HEAD + "WHERE id=#{id}")
    Head byIdForHead(long id);

    @Select(HEAD + "ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}")
    List<Head> list(long offset, int limit);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(HEAD + "WHERE doc_id=#{docId} ORDER BY id FOR UPDATE")
    Head lock(String docId);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(HEAD + "WHERE id=#{id} ORDER BY id FOR UPDATE")
    Head lockById(long id);

    @Select(VERSION + "WHERE document_id=#{documentId} ORDER BY version_no DESC LIMIT #{limit} OFFSET #{offset}")
    List<Version> versions(long documentId, long offset, int limit);

    @Select(VERSION + "WHERE document_id=#{documentId} AND version_no=#{no}")
    Version version(long documentId, int no);

    @Select(VERSION + "WHERE id=#{id}")
    Version byId(long id);

    @Select("SELECT markdown_content FROM rule_document_version WHERE id=#{id}")
    String markdown(long id);

    @Select("""
            SELECT id, request_sha256 FROM rule_document_version
            WHERE created_by=#{user} AND request_id=#{key}
            UNION ALL
            SELECT CAST(JSON_EXTRACT(draft_replays,CONCAT(#{path},'.version')) AS SIGNED),
                   JSON_UNQUOTE(JSON_EXTRACT(draft_replays,CONCAT(#{path},'.digest')))
            FROM rule_document WHERE JSON_CONTAINS_PATH(draft_replays,'one',#{path})
            """)
    Receipt receipt(long user, String key, String path);

    @Update("""
            UPDATE rule_document SET draft_replays=JSON_SET(draft_replays,#{path},
                JSON_OBJECT('version',#{version.id},'digest',#{digest})),updated_at=updated_at
            WHERE id=#{version.documentId}
            """)
    int rememberReplay(Version version, String path, String digest);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(VERSION + "WHERE document_id=#{documentId} AND version_no=#{no} FOR UPDATE")
    Version lockVersion(long documentId, int no);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(VERSION + "WHERE document_id=#{documentId} AND id IN (#{active}, #{target}) ORDER BY id FOR UPDATE")
    List<Version> lockVersions(long documentId, Long active, Long target);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(VERSION + """
            WHERE document_id=#{documentId} AND status='DRAFT'
            ORDER BY version_no DESC LIMIT 1 FOR UPDATE
            """)
    Version latestDraft(long documentId);

    @Select("""
            SELECT d.doc_id, v.version_no, v.content_sha256, OCTET_LENGTH(v.markdown_content), v.chunk_count
            FROM rule_document d JOIN rule_document_version v ON d.active_version_id=v.id
            WHERE d.status='ACTIVE' ORDER BY d.doc_id
            """)
    List<Entry> activeEntries();

    @Select("""
            <script>
            SELECT d.doc_id, v.version_no, v.content_sha256, v.markdown_content, v.chunk_manifest_json
            FROM rule_document d JOIN rule_document_version v ON d.id=v.document_id
            WHERE (d.doc_id,v.version_no) IN
            <foreach collection="entries" item="e" open="(" separator="," close=")">
            (#{e.docId},#{e.versionNo})
            </foreach>
            ORDER BY d.doc_id
            </script>
            """)
    List<Body> loadBodies(@Param("entries") List<Entry> entries);

    @Insert("""
            INSERT INTO rule_document (doc_id,title,status,latest_version_no,created_by,updated_by)
            VALUES (#{docId},#{title},'DRAFT_ONLY',1,#{user},#{user})
            """)
    int create(String docId, String title, long user);

    @Update("""
            UPDATE rule_document SET latest_version_no=latest_version_no+1, updated_by=#{user},
              title=IF(status='DRAFT_ONLY',#{title},title)
            WHERE id=#{head.id} AND latest_version_no=#{head.latestVersionNo} AND status<>'ARCHIVED'
            """)
    int advance(Head head, String title, long user);

    @Insert("""
            INSERT INTO rule_document_version (document_id,version_no,title,markdown_content,content_sha256,
              chunk_count,chunk_manifest_json,status,created_by,request_id,request_sha256)
            VALUES (#{documentId},#{no},#{title},#{text},#{hash},#{chunks},#{manifest},'DRAFT',#{user},#{key},#{digest})
            """)
    int draft(long documentId, int no, String title, String text, String hash, int chunks,
              String manifest, long user, String key, String digest);

    @Insert("""
            INSERT INTO rule_document_version (document_id,version_no,title,markdown_content,content_sha256,
              chunk_count,chunk_manifest_json,status,rollback_from_version_no,created_by)
            SELECT document_id,#{no},title,markdown_content,content_sha256,chunk_count,chunk_manifest_json,
                   'PUBLISHING',version_no,#{user} FROM rule_document_version WHERE id=#{source} AND status='SUPERSEDED'
            """)
    int rollbackCopy(long source, int no, long user);

    @Update("""
            UPDATE rule_document_version SET status=#{next} WHERE id=#{id} AND status=#{previous}
            """)
    int transition(long id, VersionStatus previous, VersionStatus next);

    @Update("""
            UPDATE rule_document SET status='ACTIVE',active_version_id=#{target.id},title=#{target.title},updated_by=#{user}
            WHERE id=#{target.documentId} AND status<>'ARCHIVED'
            """)
    int activate(Version target, long user);

    @Update("""
            UPDATE rule_document SET status='ARCHIVED',active_version_id=NULL,updated_by=#{user}
            WHERE id=#{id} AND status='ACTIVE'
            """)
    int archive(long id, long user);
}
