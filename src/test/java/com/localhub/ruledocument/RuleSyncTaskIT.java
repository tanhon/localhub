package com.localhub.ruledocument;

import com.localhub.ruledocument.client.RuleClientException;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.Draft;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RuleSyncTaskIT extends RuleIntegrationSupport {
    @Autowired PlatformTransactionManager manager;

    @Test
    void j06ExpiredAndReclaimedAttemptsCannotWrite() throws Exception {
        create("one");
        String id = publish("one",1).taskId();
        var winners = race(() -> worker.claim() != null, () -> worker.claim() != null);
        assertEquals(1,winners.stream().filter(Boolean::booleanValue).count());
        Task old = tasks.find(id);
        assertEquals(1,old.attemptCount());
        assertNull(worker.claim());
        expire();
        assertEquals(0,tasks.fail(id,old.attemptId(),"TIMEOUT"));
        Task current = worker.claim();
        assertNotEquals(old.attemptId(),current.attemptId());
        assertEquals(2,current.attemptCount());
        assertEquals(0,tasks.succeed(id,old.attemptId(),"[{}]","{}"));
        assertEquals(0,tasks.fail(id,old.attemptId(),"TIMEOUT"));
        assertEquals(0,tasks.backoff(id,old.attemptId(),"TIMEOUT",5));
        assertFalse(worker.finish(old,null));
        assertFalse(worker.fail(old,new RuleClientException("TIMEOUT",true)));
        assertEquals(current.attemptId(),tasks.find(id).attemptId());
    }

    @Test
    void j07FinalLeaseExhaustionReleasesCursor() {
        create("one");
        String id = publish("one",1).taskId();
        for (int i=1; i<=5; i++) {
            assertEquals(i,worker.claim().attemptCount());
            expire();
        }
        assertNull(worker.claim());
        assertEquals(TaskStatus.FAILED,sync.get(id).status());
        assertEquals("LEASE_EXHAUSTED",sync.get(id).errorCode());
        assertNull(sync.get(id).leaseUntil());
        assertEquals(VersionStatus.FAILED,docs.detail("one",1).version().status());
        assertNull(tx.run(tasks::lockCursor).activeTaskId());
        assertEquals(0,tasks.published().revision());
        create("two");
        assertEquals(2,publish("two",1).syncRevision());
    }

    @Test
    void j08Tx2FailureRollsBackAndReplaysSameRevision() {
        live("one");
        var before = snapshots.read(tasks.published());
        docs.draft(ADMIN,"one",new Draft(key(),text("v2")));
        String id = publish("one",2).taskId();
        jdbc.execute("""
                CREATE TRIGGER fail_pointer BEFORE UPDATE ON rule_document FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected pointer failure'
                """);
        try {
            assertThrows(DataAccessException.class,worker::runOnce);
        } finally {
            jdbc.execute("DROP TRIGGER fail_pointer");
        }
        assertEquals(TaskStatus.RUNNING,sync.get(id).status());
        assertEquals(VersionStatus.ACTIVE,docs.detail("one",1).version().status());
        assertEquals(VersionStatus.PUBLISHING,docs.detail("one",2).version().status());
        assertEquals(before,snapshots.read(tasks.published()));
        assertEquals(1,gc.activeRevision());
        assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                "UPDATE rule_document_version SET status='ACTIVE' WHERE version_no=2"));
        var prepared = request;
        expire();
        worker.runOnce();
        assertEquals(prepared,request);
        assertEquals(TaskStatus.SUCCEEDED,sync.get(id).status());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rule_document_version WHERE status='ACTIVE'",Integer.class));
        assertEquals(2,tasks.published().revision());
    }

    @Test
    void j09CancelRetryAndTerminalMatrix() {
        create("one");
        String id = publish("one",1).taskId();
        conflict(() -> sync.control(ADMIN,id,key(),false));
        String cancel = key();
        sync.control(ADMIN,id,cancel,true);
        assertEquals(TaskStatus.CANCELLED,sync.control(ADMIN,id,cancel,true).status());
        assertEquals(VersionStatus.CANCELLED,docs.detail("one",1).version().status());
        rejectBoth(id);
        conflict(() -> publish("one",1));
        create("two");
        String second = publish("two",1).taskId();
        Task running = worker.claim();
        rejectBoth(second);
        assertTrue(worker.fail(running,new RuleClientException("RULE_SYNC_TIMEOUT",true)));
        assertNull(worker.claim());
        String retry = key();
        assertEquals(TaskStatus.PENDING,sync.control(ADMIN,second,retry,false).status());
        conflict(() -> sync.control(ADMIN,second,retry,true));
        syncStatus = 503;
        worker.runOnce();
        assertEquals(TaskStatus.RETRY_WAIT,sync.get(second).status());
        assertEquals(2,sync.get(second).attemptCount());
        assertEquals(TaskStatus.RETRY_WAIT,sync.control(ADMIN,second,retry,false).status());
        assertEquals(TaskStatus.CANCELLED,sync.control(ADMIN,second,key(),true).status());
        assertNull(tx.run(tasks::lockCursor).activeTaskId());
        syncStatus = 200;
        live("three");
        rejectBoth(jdbc.queryForObject("SELECT task_id FROM rule_sync_task WHERE status='SUCCEEDED'",String.class));
    }

    private void rejectBoth(String task) {
        conflict(() -> sync.control(ADMIN,task,key(),true));
        conflict(() -> sync.control(ADMIN,task,key(),false));
    }

    @Test
    void j10RetryBudgetAndNonRetryableFailurePreservePublishedVersion() {
        live("one");
        var before = snapshots.read(tasks.published());
        docs.draft(ADMIN,"one",new Draft(key(),text("v2")));
        String id = publish("one",2).taskId();
        syncStatus = 503;
        for (int delay : List.of(5,15,45,120)) {
            worker.runOnce();
            assertEquals(TaskStatus.RETRY_WAIT,sync.get(id).status());
            assertEquals(delay,jdbc.queryForObject("""
                    SELECT TIMESTAMPDIFF(SECOND,updated_at,next_retry_at) FROM rule_sync_task WHERE task_id=?
                    """,Integer.class,id));
            jdbc.update("UPDATE rule_sync_task SET next_retry_at=NOW(3) WHERE task_id=?",id);
        }
        worker.runOnce();
        assertEquals(TaskStatus.FAILED,sync.get(id).status());
        rejectBoth(id);
        assertEquals(VersionStatus.FAILED,docs.detail("one",2).version().status());
        syncStatus = 422;
        var check = sync.submit(ADMIN,Operation.RECONCILE,null,null,key());
        worker.runOnce();
        assertEquals(TaskStatus.FAILED,sync.get(check.taskId()).status());
        assertEquals(1,sync.get(check.taskId()).attemptCount());
        assertEquals(before,snapshots.read(tasks.published()));
    }

    @Test
    void mismatchedPointManifestCannotReplaceLiveSnapshotOrRunGc() {
        live("one");
        var before = snapshots.read(tasks.published());
        docs.draft(ADMIN,"one",new Draft(key(),text("v2")));
        var task = publish("one",2);
        corruptManifest = true;
        worker.runOnce();
        assertEquals("INVALID_POINT_MANIFEST",sync.get(task.taskId()).errorCode());
        assertEquals(VersionStatus.FAILED,docs.detail("one",2).version().status());
        assertEquals(before,snapshots.read(tasks.published()));
        assertEquals(1,gc.activeRevision());
    }

    @Test
    void j11AllHttpMethodsRefuseTransactions() {
        tx.run(() -> {
            assertThrows(IllegalTransactionStateException.class, () -> python.preview("one",text("one")));
            assertThrows(IllegalTransactionStateException.class, () -> python.sync(null));
            assertThrows(IllegalTransactionStateException.class, () -> python.gc(new GcRequest(1,List.of())));
            return null;
        });
    }

    @Test
    void j12NewReadCommittedTransactionSuspendsOuterAndRejectsIncompatibleJoin() {
        var outer = new TransactionTemplate(manager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.executeWithoutResult(status -> {
            Long connection = jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class);
            var join = new TransactionTemplate(manager);
            join.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            assertThrows(IllegalTransactionStateException.class, () -> join.execute(s -> null));
            tx.run(() -> {
                assertNotEquals(connection,jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class));
                assertEquals("READ-COMMITTED",jdbc.queryForObject("SELECT @@transaction_isolation",String.class));
                return null;
            });
            assertEquals(connection,jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class));
        });
    }
}
