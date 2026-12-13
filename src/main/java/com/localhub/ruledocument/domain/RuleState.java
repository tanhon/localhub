package com.localhub.ruledocument.domain;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;

import java.time.LocalDateTime;

public final class RuleState {
    private RuleState() {}

    public enum Operation { PUBLISH, ROLLBACK, ARCHIVE, RECONCILE }

    public enum VersionStatus {
        DRAFT, PUBLISHING, ACTIVE, SUPERSEDED, FAILED, CANCELLED;

        public void requireSource(Operation operation) {
            boolean valid = switch (operation) {
                case PUBLISH -> this == DRAFT;
                case ROLLBACK -> this == SUPERSEDED;
                case ARCHIVE -> this == ACTIVE;
                case RECONCILE -> false;
            };
            if (!valid) throw new BusinessException(ErrorCode.CONFLICT, "当前版本不支持此操作");
        }
    }

    public enum TaskStatus {
        PENDING, RUNNING, RETRY_WAIT, SUCCEEDED, FAILED, CANCELLED;

        public void requireControl(boolean cancel) {
            if (this != RETRY_WAIT && !(cancel && this == PENDING)) {
                throw new BusinessException(ErrorCode.CONFLICT, "当前任务不能取消或重试");
            }
        }
    }

    public record Cursor(long currentRevision, long lastSyncedRevision, String activeTaskId) {}

    public record Head(long id, String docId, String title, String status, Long activeVersionId,
                       int latestVersionNo, LocalDateTime updatedAt) {
        public void requireWritable() {
            if ("ARCHIVED".equals(status)) throw new BusinessException(ErrorCode.CONFLICT, "文档已归档");
        }
    }

    public record Version(long id, long documentId, int versionNo, String title, String contentSha256,
                          int chunkCount, int byteCount, VersionStatus status, Integer rollbackFromVersionNo,
                          long createdBy, LocalDateTime createdAt) {}

    public record Entry(String docId, int versionNo, String contentSha256, int byteCount, int chunkCount) {}

    public record Body(String docId, int versionNo, String contentSha256, String markdownContent,
                       String chunkManifestJson) {}

    public record Receipt(long versionId, String requestSha256) {}

    public record Task(String taskId, long syncRevision, long baseRevision, Operation operationType,
                       Long documentId, Long targetVersionId, TaskStatus status, String snapshotManifestJson,
                       String snapshotSha256, String indexProfile, long createdBy, String requestSha256,
                       String attemptId, int attemptCount, int maxAttempts, boolean due,
                       LocalDateTime nextRetryAt, LocalDateTime leaseUntil, LocalDateTime finishedAt,
                       String errorCode, String ingestSummaryJson, String controlRequests) {}

    public record Published(long revision, String snapshotSha256, String indexProfile) {}
}
