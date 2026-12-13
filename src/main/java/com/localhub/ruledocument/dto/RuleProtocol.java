package com.localhub.ruledocument.dto;

import java.util.List;

/** Python 侧严格拒绝额外字段。内部传输对象与管理端返回值分开定义。 */
public final class RuleProtocol {
    private RuleProtocol() {}

    public record PreviewRequest(String docId, String markdown) {}
    public record Chunk(String logicalPointId, String sectionAnchor, int chunkIndex,
                        String title, String source, String contentHash) {}
    public record Preview(String docId, String title, String contentSha256, int chunkCount,
                          String indexProfile, List<Chunk> chunks) {}
    public record Point(String logicalPointId, String physicalPointId, String contentHash, String docId) {}
    public record Document(String docId, int versionNo, String contentSha256, String markdown) {}
    public record SyncRequest(long revision, long baseRevision, String snapshotSha256, String indexProfile,
                              List<Point> basePointManifest, List<Document> documents) {}
    public record Summary(int totalDocuments, int totalChunks, int reusedChunks, int embeddedChunks,
                          int embeddingHttpBatches, int newPoints, int retiredPoints) {}
    public record Prepared(long revision, String snapshotSha256, String indexProfile, String status,
                           boolean idempotentReplay, Summary summary, List<Point> pointManifest) {}
    public record GcRequest(long activeRevision, List<String> protectedPhysicalPointIds) {}
    public record GcResult(int deletedPoints, int protectedPoints) {}
    public record Snapshot(boolean initialized, long revision, String snapshotSha256, String indexProfile,
                           List<Document> documents, List<Point> pointManifest) {}
}
