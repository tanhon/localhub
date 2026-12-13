package com.localhub.ruledocument.service;

import com.localhub.auth.service.AccountWriteGuard;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.ruledocument.client.PythonRuleClient;
import com.localhub.ruledocument.domain.RuleHashes;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.*;
import com.localhub.ruledocument.mapper.RuleDocumentMapper;
import com.localhub.ruledocument.mapper.RuleSyncMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static com.localhub.ruledocument.service.RuleTransactions.*;

@Service
@RequiredArgsConstructor
public class RuleDocumentServiceImpl {
    private final RuleDocumentMapper documents;
    private final RuleSyncMapper tasks;
    private final AccountWriteGuard guard;
    private final PythonRuleClient python;
    private final RuleTransactions tx;
    private final JsonMapper json;

    public PageResponse<Head> list(int page, int size) {
        return PageResponse.of(documents.count(), page, size, documents.list((page - 1L) * size, size));
    }

    public PageResponse<Version> versions(String docId, int page, int size) {
        Head head = required(documents.find(docId));
        return PageResponse.of(head.latestVersionNo(), page, size, documents.versions(head.id(), (page - 1L) * size, size));
    }

    public Detail detail(String docId, int no) {
        Version version = required(documents.version(required(documents.find(docId)).id(), no));
        return new Detail(version, documents.markdown(version.id()));
    }

    public Version create(Admin admin, Create request) {
        return save(admin, request.docId(), request.requestId(), request.markdownContent(), true);
    }

    public Version draft(Admin admin, String docId, Draft request) {
        return save(admin, docId, request.requestId(), request.markdownContent(), false);
    }

    private Version save(Admin admin, String docId, String key, String raw, boolean create) {
        if (!docId.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
            throw new BusinessException(ErrorCode.UNPROCESSABLE_ENTITY, "文档标识须为 1 到 64 位小写英文、数字、横线或下划线，首位为字母或数字");
        }
        if (raw.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE, "单篇规则不能超过 64 KiB");
        }
        String text = RuleHashes.normalize(raw);
        String hash = RuleHashes.sha256(text);
        String digest = RuleHashes.sha256((create ? "CREATE|" : "DRAFT|") + docId + "|" + hash);
        long user = admin.userId();
        String path = "$.\"" + RuleHashes.sha256(user + "|" + key) + "\"";
        // 已经落库的请求重放无需依赖 Python 在线。并发首提在预览后持锁复查。
        var preview = documents.receipt(user, key, path) == null ? python.preview(docId, text) : null;
        return tx.run(() -> {
            tasks.lockCursor();
            Head head = documents.lock(docId);
            var receipt = documents.receipt(user, key, path);
            if (receipt != null) {
                guard.requireCurrent(user, admin.authVersion());
                sameRequest(receipt.requestSha256(), digest);
                return documents.byId(receipt.versionId());
            }
            if (create && head != null) throw new BusinessException(ErrorCode.CONFLICT, "文档标识已存在");
            int no = 1;
            Version duplicate = null;
            if (!create) {
                required(head).requireWritable();
                no = head.latestVersionNo() + 1;
                Version latest = documents.latestDraft(head.id());
                Version active = head.activeVersionId() == null ? null : documents.byId(head.activeVersionId());
                if (active != null && hash.equals(active.contentSha256())) duplicate = active;
                else if (latest != null && hash.equals(latest.contentSha256())) duplicate = latest;
            }
            guard.requireCurrent(user, admin.authVersion());
            if (duplicate != null) {
                changed(documents.rememberReplay(duplicate, path, digest));
                return duplicate;
            }
            if (create) {
                changed(documents.create(docId, preview.title(), user));
                head = documents.find(docId);
            } else {
                changed(documents.advance(head, preview.title(), user));
            }
            changed(documents.draft(head.id(), no, preview.title(), text, hash, preview.chunkCount(),
                    json.writeValueAsString(preview.chunks()), user, key, digest));
            return documents.version(head.id(), no);
        });
    }
}
