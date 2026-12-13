package com.localhub.ruledocument.service;

import com.localhub.ruledocument.client.PythonRuleClient;
import com.localhub.ruledocument.client.RuleClientException;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import com.localhub.ruledocument.mapper.RuleSyncMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static com.localhub.ruledocument.service.RuleTransactions.changed;

@Service
@RequiredArgsConstructor
public class RuleSyncWorker {
    private static final Logger log = LoggerFactory.getLogger(RuleSyncWorker.class);
    private static final int[] DELAYS = {5, 15, 45, 120};
    private final RuleTransactions tx;
    private final RuleSyncMapper tasks;
    private final RuleSyncServiceImpl sync;
    private final RuleSnapshots snapshots;
    private final PythonRuleClient python;
    private final JsonMapper json;

    public void runOnce() {
        Task task = claim();
        if (task == null) return;
        Prepared result;
        try {
            var candidate = snapshots.candidate(task);
            result = python.sync(candidate.request());
            candidate.verify(result);
        } catch (RuleClientException failure) {
            fail(task, failure);
            return;
        }

        // 只有本次领取的 TX2 真正提交后才允许清理。提交失败留待租约到期重放。
        if (!finish(task, result)) return;
        try {
            python.gc(new GcRequest(task.syncRevision(), result.pointManifest().stream()
                    .map(Point::physicalPointId).toList()));
        } catch (RuntimeException failure) {
            log.warn("规则物理点清理失败 revision={} type={}", task.syncRevision(), failure.getClass().getSimpleName());
        }
    }

    public Task claim() {
        return tx.run(() -> {
            String id = tasks.lockCursor().activeTaskId();
            if (id == null) return null;
            Task task = sync.lockTask(id);
            if (!task.due()) return null;
            if (task.attemptCount() == task.maxAttempts()) {
                changed(tasks.exhaust(id, task.attemptId()));
                sync.terminate(task, VersionStatus.FAILED);
                return null;
            }
            changed(tasks.claim(id, UUID.randomUUID().toString()));
            return tasks.find(id);
        });
    }

    public boolean finish(Task claim, Prepared result) {
        return tx.run(() -> {
            Task task = owner(claim);
            if (task == null) return false;
            int rows = tasks.succeed(task.taskId(), claim.attemptId(), json.writeValueAsString(result.pointManifest()),
                    json.writeValueAsString(result.summary()));
            if (rows == 0) return false;
            changed(rows);
            sync.activate(task);
            return true;
        });
    }

    public boolean fail(Task claim, RuleClientException failure) {
        return tx.run(() -> {
            Task task = owner(claim);
            if (task == null) return false;
            boolean retry = failure.retryable() && task.attemptCount() < task.maxAttempts();
            int rows = retry
                    ? tasks.backoff(task.taskId(), claim.attemptId(), failure.code(), DELAYS[task.attemptCount()-1])
                    : tasks.fail(task.taskId(), claim.attemptId(), failure.code());
            if (rows == 0) return false;
            changed(rows);
            if (!retry) sync.terminate(task, VersionStatus.FAILED);
            return true;
        });
    }

    private Task owner(Task claim) {
        if (!claim.taskId().equals(tasks.lockCursor().activeTaskId())) return null;
        Task task = sync.lockTask(claim.taskId());
        return task.status() == TaskStatus.RUNNING && claim.attemptId().equals(task.attemptId()) ? task : null;
    }
}
