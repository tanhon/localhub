package com.localhub.ruledocument.service;

import com.localhub.ruledocument.client.RuleClientException;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import com.localhub.ruledocument.mapper.RuleDocumentMapper;
import com.localhub.ruledocument.mapper.RuleSyncMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class RuleSnapshots {
    private final RuleSyncMapper tasks;
    private final RuleDocumentMapper documents;
    private final JsonMapper json;

    public Published published() {
        return tasks.published();
    }

    /** 按第一次查询读到的已提交 revision 取不可变数据，期间再有发布也不会混读。 */
    public Snapshot read(Published published) {
        long revision = published.revision();
        if (revision == 0) return new Snapshot(false, 0, null, null, List.of(), List.of());
        return new Snapshot(true, revision, published.snapshotSha256(), published.indexProfile(),
                documents(bodies(tasks.manifest(revision))), points(revision));
    }

    Candidate candidate(Task task) {
        var bodies = bodies(task.snapshotManifestJson());
        var expected = new HashMap<String, Fingerprint>();
        for (Body body : bodies) {
            for (Chunk chunk : json.readValue(body.chunkManifestJson(), Chunk[].class)) {
                expected.put(chunk.logicalPointId(), new Fingerprint(body.docId(), chunk.contentHash()));
            }
        }
        return new Candidate(new SyncRequest(task.syncRevision(), task.baseRevision(), task.snapshotSha256(),
                task.indexProfile(), points(task.baseRevision()), documents(bodies)), expected);
    }

    record Fingerprint(String docId, String contentHash) {}

    record Candidate(SyncRequest request, Map<String, Fingerprint> expected) {
        void verify(Prepared result) {
            if (expected.size() != result.pointManifest().size() || result.pointManifest().stream()
                    .anyMatch(p -> !new Fingerprint(p.docId(), p.contentHash()).equals(expected.get(p.logicalPointId())))) {
                throw new RuleClientException("INVALID_POINT_MANIFEST", false);
            }
        }
    }

    private List<Point> points(long revision) {
        return revision == 0 ? List.of() : List.of(json.readValue(tasks.points(revision), Point[].class));
    }

    private List<Body> bodies(String manifest) {
        List<Entry> entries = List.of(json.readValue(manifest, Entry[].class));
        var bodies = documents.loadBodies(entries);
        if (bodies.size() != entries.size()) throw new IllegalStateException("规则版本清单不完整");
        return bodies;
    }

    private List<Document> documents(List<Body> bodies) {
        return bodies.stream().map(b -> new Document(b.docId(), b.versionNo(), b.contentSha256(), b.markdownContent())).toList();
    }
}
