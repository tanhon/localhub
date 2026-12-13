package com.localhub.ruledocument.service;

import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.ruledocument.domain.RuleHashes;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.*;
import com.localhub.ruledocument.dto.RuleProtocol.Summary;
import com.localhub.ruledocument.mapper.RuleDocumentMapper;
import com.localhub.ruledocument.mapper.RuleSyncMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.UUID;

import static com.localhub.ruledocument.domain.RuleState.Operation.*;
import static com.localhub.ruledocument.domain.RuleState.VersionStatus.*;
import static com.localhub.ruledocument.service.RuleTransactions.*;

@Service
public class RuleSyncServiceImpl {
    private final RuleDocumentMapper documents;
    private final RuleSyncMapper tasks;
    private final AccountWriteGuard guard;
    private final RuleTransactions tx;
    private final JsonMapper json;
    private final String profile;

    public RuleSyncServiceImpl(RuleDocumentMapper documents, RuleSyncMapper tasks, AccountWriteGuard guard,
                               RuleTransactions tx, JsonMapper json, @Value("${localhub.rule-sync.index-profile}") String profile) {
        this.documents = documents;
        this.tasks = tasks;
        this.guard = guard;
        this.tx = tx;
        this.json = json;
        this.profile = profile;
    }

    public TaskView get(String id) {
        Task task = required(tasks.find(id));
        return new TaskView(id, task.syncRevision(), task.baseRevision(), task.operationType(),
                task.documentId(), task.targetVersionId(), task.status(), task.attemptCount(), task.maxAttempts(),
                task.nextRetryAt(), task.leaseUntil(), task.finishedAt(), task.errorCode(),
                task.ingestSummaryJson() == null ? null : json.readValue(task.ingestSummaryJson(), Summary.class));
    }

    /** TX1 只冻结版本号、指纹与资源用量。正文和基线点清单在领取提交后加载。 */
    public TaskView submit(Admin admin, Operation op, String docId, Integer versionNo, String key) {
        String digest = RuleHashes.sha256(op + "|" + docId + "|" + versionNo);
        return tx.run(() -> {
            Cursor cursor = tasks.lockCursor();
            long user = admin.userId();
            Task previous = tasks.receipt(user, key);
            if (previous != null) {
                guard.requireCurrent(user, admin.authVersion());
                sameRequest(previous.requestSha256(), digest);
                return get(previous.taskId());
            }
            if (cursor.activeTaskId() != null) throw new BusinessException(ErrorCode.CONFLICT, "已有规则任务正在同步");
            Head head = op == RECONCILE ? null : required(documents.lock(docId));
            if (head != null) head.requireWritable();
            Version source = null;
            if (op == PUBLISH || op == ROLLBACK) {
                source = required(documents.lockVersion(head.id(), versionNo));
                source.status().requireSource(op);
            } else if (op == ARCHIVE) {
                if (head.activeVersionId() == null) throw new BusinessException(ErrorCode.CONFLICT, "文档尚未生效");
                documents.lockVersions(head.id(), head.activeVersionId(), null).getFirst().status().requireSource(op);
            }

            // 所有改变生效指针的事务都持有游标锁，其余生效文档只需读取元数据。
            var entries = new ArrayList<>(documents.activeEntries());
            entries.removeIf(e -> e.docId().equals(docId));
            int no = 0;
            if (source != null) {
                no = op == ROLLBACK ? head.latestVersionNo() + 1 : source.versionNo();
                entries.add(new Entry(docId, no, source.contentSha256(), source.byteCount(), source.chunkCount()));
            }
            entries.sort(Comparator.comparing(Entry::docId));
            String hash = RuleHashes.snapshot(profile, entries);
            guard.requireCurrent(user, admin.authVersion());
            Long target = null;
            if (op == ROLLBACK) {
                changed(documents.advance(head, source.title(), user));
                changed(documents.rollbackCopy(source.id(), no, user));
                target = documents.version(head.id(), no).id();
            } else if (op == PUBLISH) {
                target = source.id();
                changed(documents.transition(target, DRAFT, PUBLISHING));
            }
            String id = UUID.randomUUID().toString();
            long revision = cursor.currentRevision() + 1;
            changed(tasks.insert(id, revision, cursor.lastSyncedRevision(), op, head == null ? null : head.id(),
                    target, json.writeValueAsString(entries), hash, profile, user, key, digest));
            changed(tasks.start(id, revision));
            return get(id);
        });
    }

    public TaskView control(Admin admin, String id, String key, boolean cancel) {
        return tx.run(() -> {
            Cursor cursor = tasks.lockCursor();
            Task task = lockTask(id);
            guard.requireCurrent(admin.userId(), admin.authVersion());
            String token = RuleHashes.sha256(admin.userId() + "|" + key);
            String digest = RuleHashes.sha256((cancel ? "CANCEL|" : "RETRY|") + id);
            var receipt = json.readTree(task.controlRequests()).get(token);
            if (receipt != null) {
                sameRequest(receipt.asString(), digest);
                return get(id);
            }
            task.status().requireControl(cancel);
            if (!id.equals(cursor.activeTaskId())) throw new BusinessException(ErrorCode.CONFLICT, "任务已失效");
            String path = "$.\"" + token + "\"";
            if (cancel) {
                changed(tasks.cancel(id, path, digest));
                terminate(task, CANCELLED);
            } else {
                changed(tasks.retry(id, path, digest));
            }
            return get(id);
        });
    }

    /** 持游标锁后先用普通读定位目标，再按文档、版本、任务的顺序加行锁。 */
    Task lockTask(String id) {
        Task hint = required(tasks.find(id));
        if (hint.documentId() != null) {
            Head head = required(documents.lockById(hint.documentId()));
            documents.lockVersions(head.id(), head.activeVersionId(), hint.targetVersionId());
        }
        return required(tasks.lock(id));
    }

    void terminate(Task task, VersionStatus status) {
        if (task.targetVersionId() != null) changed(documents.transition(task.targetVersionId(), PUBLISHING, status));
        changed(tasks.release(task.taskId()));
    }

    void activate(Task task) {
        if (task.operationType() != RECONCILE) {
            Long old = documents.byIdForHead(task.documentId()).activeVersionId();
            if (old != null) changed(documents.transition(old, ACTIVE, SUPERSEDED));
            if (task.operationType() == ARCHIVE) {
                changed(documents.archive(task.documentId(), task.createdBy()));
            } else {
                Version target = documents.byId(task.targetVersionId());
                changed(documents.transition(target.id(), PUBLISHING, ACTIVE));
                changed(documents.activate(target, task.createdBy()));
            }
        }
        changed(tasks.commitRevision(task.taskId(), task.syncRevision()));
    }
}
