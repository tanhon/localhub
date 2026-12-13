package com.localhub.ruledocument;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RuleDocumentIT extends RuleIntegrationSupport {
    @Test
    void j01ConcurrentPublishHasOneWinner() throws Exception {
        create("one");
        create("two");
        var results = race(() -> tryPublish("one"), () -> tryPublish("two"));
        assertEquals(List.of(202,409), results.stream().sorted().toList());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rule_sync_task", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rule_document_version WHERE status='PUBLISHING'", Integer.class));
    }

    private int tryPublish(String doc) {
        try {
            publish(doc,1);
            return 202;
        } catch (BusinessException ex) {
            return ex.getErrorCode().getCode();
        }
    }

    @Test
    void j02DraftNumbersAndContentDedup() throws Exception {
        create("one");
        var results = race(() -> docs.draft(ADMIN,"one",new Draft(key(),text("a"))).versionNo(),
                () -> docs.draft(ADMIN,"one",new Draft(key(),text("b"))).versionNo());
        assertEquals(List.of(2,3), results.stream().sorted().toList());
        var last = docs.detail("one",3);
        var repeated = new Draft(key(),"  " + last.markdownContent() + "\r\n");
        assertEquals(last.version(), docs.draft(ADMIN,"one",repeated));
        assertEquals(last.version(), docs.draft(ADMIN,"one",repeated));
        conflict(() -> docs.draft(ADMIN,"one",new Draft(repeated.requestId(),text("changed"))));
        assertEquals(3,docs.versions("one",1,10).total());
        assertFalse(json.writeValueAsString(docs.versions("one",1,10)).contains("markdownContent"));
        assertFalse(json.writeValueAsString(docs.list(1,10)).contains("markdownContent"));
    }

    @Test
    void j03RequestReplayBeforeAndAfterCommit() throws Exception {
        var create = new Create(key(),"one",text("first"));
        var v1 = docs.create(ADMIN,create);
        assertEquals(v1,docs.create(ADMIN,create));
        conflict(() -> docs.create(ADMIN,new Create(create.requestId(),"one",text("other"))));
        String key = key();
        var ids = race(() -> sync.submit(ADMIN,Operation.PUBLISH,"one",1,key).taskId(),
                () -> sync.submit(ADMIN,Operation.PUBLISH,"one",1,key).taskId());
        assertEquals(ids.getFirst(),ids.getLast());
        conflict(() -> sync.submit(ADMIN,Operation.PUBLISH,"one",2,key));
        worker.runOnce();
        assertEquals(TaskStatus.SUCCEEDED,sync.submit(ADMIN,Operation.PUBLISH,"one",1,key).status());
        assertEquals(1,tasks.published().revision());
    }

    @Test
    void j04AccountGuardCoversDraftSubmissionAndControlButNotWorker() {
        create("one");
        jdbc.update("UPDATE app_user SET status='DISABLED' WHERE id=1");
        assertEquals(ErrorCode.UNAUTHORIZED,assertThrows(BusinessException.class, () -> publish("one",1)).getErrorCode());
        assertEquals(ErrorCode.UNAUTHORIZED,assertThrows(BusinessException.class,
                () -> docs.draft(ADMIN,"one",new Draft(key(),text("other")))).getErrorCode());
        assertEquals(1,docs.list(1,10).records().getFirst().latestVersionNo());
        jdbc.update("UPDATE app_user SET status='ENABLED' WHERE id=1");
        var current = new Admin(1,jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=1",String.class));
        var task = sync.submit(current,Operation.PUBLISH,"one",1,key());
        jdbc.update("UPDATE app_user SET status='DISABLED' WHERE id=1");
        assertEquals(ErrorCode.UNAUTHORIZED,assertThrows(BusinessException.class,
                () -> sync.control(current,task.taskId(),key(),true)).getErrorCode());
        worker.runOnce();
        assertEquals(TaskStatus.SUCCEEDED,sync.get(task.taskId()).status());
    }

    @Test
    void j05RollbackCopiesHistoryArchiveProtectsLastDocumentAndReconcileRunsGc() {
        assertFalse(snapshots.read(snapshots.published()).initialized());
        conflict(() -> sync.submit(ADMIN,Operation.RECONCILE,null,null,key()));
        live("z");
        conflict(() -> sync.submit(ADMIN,Operation.ARCHIVE,"z",null,key()));
        conflict(() -> sync.submit(ADMIN,Operation.ROLLBACK,"z",1,key()));
        docs.draft(ADMIN,"z",new Draft(key(),text("v2")));
        publish("z",2);
        assertEquals(1,snapshots.read(snapshots.published()).documents().getFirst().versionNo());
        worker.runOnce();
        assertEquals(1,request.basePointManifest().size());
        sync.submit(ADMIN,Operation.ROLLBACK,"z",1,key());
        worker.runOnce();
        assertEquals(1,docs.detail("z",3).version().rollbackFromVersionNo());
        assertEquals(text("v1"),docs.detail("z",3).markdownContent());
        assertEquals(VersionStatus.SUPERSEDED,docs.detail("z",2).version().status());
        assertEquals(VersionStatus.ACTIVE,docs.detail("z",3).version().status());
        live("a");
        assertEquals(List.of("a","z"),request.documents().stream().map(d -> d.docId()).toList());
        sync.submit(ADMIN,Operation.ARCHIVE,"z",null,key());
        worker.runOnce();
        assertNull(jdbc.queryForObject("SELECT active_version_id FROM rule_document WHERE doc_id='z'",Long.class));
        assertEquals(VersionStatus.SUPERSEDED,docs.detail("z",3).version().status());
        conflict(() -> sync.submit(ADMIN,Operation.ARCHIVE,"a",null,key()));
        gcStatus = 503;
        var task = sync.submit(ADMIN,Operation.RECONCILE,null,null,key());
        worker.runOnce();
        assertEquals(task.syncRevision(),revisionAtGc);
        assertEquals(task.syncRevision(),gc.activeRevision());
        assertEquals(TaskStatus.SUCCEEDED,sync.get(task.taskId()).status());
        var active = snapshots.read(snapshots.published());
        assertEquals(1,active.documents().size());
        assertEquals(active.pointManifest().getFirst().physicalPointId(),gc.protectedPhysicalPointIds().getFirst());
    }
}
