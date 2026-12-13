package com.localhub.ruledocument.client;

import com.localhub.ruledocument.domain.RuleHashes;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@Component
public class PythonRuleClient {
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private final HttpClient http;
    private final URI base;
    private final String token;
    private final String profile;
    private final long timeoutMs;
    private final JsonMapper json;

    public PythonRuleClient(JsonMapper json,
                            @Value("${localhub.rule-sync.python-base-url}") URI base,
                            @Value("${localhub.rule-sync.internal-token:}") String token,
                            @Value("${localhub.rule-sync.index-profile}") String profile,
                            @Value("${localhub.rule-sync.http-timeout-ms:100000}") long timeoutMs) {
        if (base.getHost() == null || !("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                || base.getUserInfo() != null || base.getRawQuery() != null || base.getFragment() != null
                || !(base.getPath().isEmpty() || "/".equals(base.getPath()))) {
            throw new IllegalArgumentException("规则服务地址只能包含协议、主机和端口");
        }
        if (timeoutMs < 1 || timeoutMs > 100000) throw new IllegalArgumentException("规则请求超时超出预算");
        this.base = base;
        this.json = json;
        // 非法头值可能被 JDK 异常消息原样带出，直接按内部凭据不可用处理。
        this.token = token.chars().allMatch(c -> c >= 32 && c < 127) ? token : "";
        this.profile = profile;
        this.timeoutMs = timeoutMs;
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Transactional(propagation = Propagation.NEVER)
    public Preview preview(String docId, String markdown) {
        Preview result = post("/internal/v1/rules/preview", new PreviewRequest(docId, markdown), Preview.class);
        if (!profile.equals(result.indexProfile())) throw new RuleClientException("INDEX_PROFILE_MISMATCH", false);
        require(docId.equals(result.docId()) && result.title() != null && !result.title().isBlank()
                && result.title().codePointCount(0, result.title().length()) <= 160
                && RuleHashes.sha256(RuleHashes.normalize(markdown)).equals(result.contentSha256())
                && result.chunkCount() >= 1 && result.chunkCount() <= 128
                && result.chunks() != null && result.chunks().size() == result.chunkCount());
        var ids = new HashSet<String>();
        for (var c : result.chunks()) {
            require(c != null && valid(UUID, c.logicalPointId()) && ids.add(c.logicalPointId())
                    && valid(HASH, c.contentHash()) && c.chunkIndex() >= 0
                    && c.sectionAnchor() != null && !c.sectionAnchor().isBlank()
                    && c.title() != null && c.source() != null);
        }
        return result;
    }

    @Transactional(propagation = Propagation.NEVER)
    public Prepared sync(SyncRequest request) {
        Prepared result = post("/internal/v1/rules/sync", request, Prepared.class);
        var summary = result.summary();
        require("PREPARED".equals(result.status()) && result.revision() == request.revision()
                && request.snapshotSha256().equals(result.snapshotSha256())
                && request.indexProfile().equals(result.indexProfile()) && summary != null
                && summary.totalDocuments() == request.documents().size()
                && summary.totalChunks() >= 1 && summary.totalChunks() <= 512
                && result.pointManifest() != null && result.pointManifest().size() == summary.totalChunks()
                && summary.reusedChunks() >= 0 && summary.embeddedChunks() >= 0
                && summary.reusedChunks() + summary.embeddedChunks() == summary.totalChunks()
                && summary.newPoints() == summary.embeddedChunks()
                && summary.embeddingHttpBatches() == (summary.embeddedChunks() + 9) / 10);
        var logical = new HashSet<String>();
        var physical = new HashSet<String>();
        for (var p : result.pointManifest()) {
            require(p != null && valid(UUID, p.logicalPointId()) && logical.add(p.logicalPointId())
                    && valid(UUID, p.physicalPointId()) && physical.add(p.physicalPointId())
                    && valid(HASH, p.contentHash()) && p.docId() != null);
        }
        require(summary.retiredPoints() == request.basePointManifest().stream()
                .filter(p -> !physical.contains(p.physicalPointId())).count());
        return result;
    }

    @Transactional(propagation = Propagation.NEVER)
    public GcResult gc(GcRequest request) {
        var result = post("/internal/v1/rules/gc", request, GcResult.class);
        require(result.deletedPoints() >= 0 && result.protectedPoints() >= request.protectedPhysicalPointIds().size());
        return result;
    }

    private static boolean valid(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static void require(boolean valid) {
        if (!valid) throw new RuleClientException("INVALID_RULE_RESPONSE", false);
    }

    private <T> T post(String path, Object payload, Class<T> type) {
        if (token.isBlank()) throw new RuleClientException("INTERNAL_TOKEN_NOT_CONFIGURED", true);
        byte[] bytes = json.writeValueAsBytes(payload);
        if (bytes.length > 2097152) throw new RuleClientException("PAYLOAD_TOO_LARGE", false);
        HttpRequest request = HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json")
                .header("X-Internal-Token", token)
                .timeout(Duration.ofMillis(timeoutMs))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var future = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // 等待完整正文也计入预算，不能只限制首个响应头。
            var response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                throw RuleClientException.response(response.statusCode(), errorCode(response.body()));
            }
            T value = json.readerFor(type).with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .with(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES).readValue(response.body());
            require(value != null);
            return value;
        } catch (JacksonException invalid) {
            throw new RuleClientException("INVALID_RULE_RESPONSE", false);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuleClientException("RULE_SYNC_INTERRUPTED", true);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            throw new RuleClientException("RULE_SYNC_TIMEOUT", true);
        } catch (ExecutionException failed) {
            throw new RuleClientException(failed.getCause() instanceof HttpTimeoutException
                    ? "RULE_SYNC_TIMEOUT" : "RULE_SYNC_UNAVAILABLE", true);
        }
    }

    private String errorCode(byte[] body) {
        try {
            return json.readTree(body).path("errorCode").asString("");
        } catch (JacksonException invalid) {
            return "";
        }
    }
}
