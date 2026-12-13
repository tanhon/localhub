package com.localhub.ruledocument.client;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;

/** 只携带本地定义的错误码，远端响应体和请求参数不进入日志或任务详情。 */
public final class RuleClientException extends BusinessException {
    private final String code;
    private final boolean retryable;

    public RuleClientException(String code, boolean retryable) {
        super(switch (code) {
            case "PAYLOAD_TOO_LARGE" -> ErrorCode.PAYLOAD_TOO_LARGE;
            case "INVALID_RULE_MARKDOWN", "INDEX_PROFILE_MISMATCH", "INVALID_REQUEST",
                 "INVALID_POINT_MANIFEST", "INVALID_RULE_DOCUMENTS", "SNAPSHOT_HASH_MISMATCH" ->
                    ErrorCode.UNPROCESSABLE_ENTITY;
            case "STALE_REVISION", "REVISION_HASH_CONFLICT" -> ErrorCode.CONFLICT;
            default -> ErrorCode.SERVICE_UNAVAILABLE;
        }, "规则索引服务请求失败 " + code);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() { return code; }
    public boolean retryable() { return retryable; }

    static RuleClientException response(int status, String remoteCode) {
        String code = switch (status) {
            case 401, 403 -> "UNAUTHORIZED";
            case 409 -> "STALE_REVISION".equals(remoteCode) ? "STALE_REVISION" : "REVISION_HASH_CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 422 -> switch (remoteCode) {
                case "INVALID_RULE_MARKDOWN", "INDEX_PROFILE_MISMATCH", "SNAPSHOT_HASH_MISMATCH",
                     "INVALID_RULE_DOCUMENTS", "INVALID_POINT_MANIFEST" -> remoteCode;
                default -> "INVALID_REQUEST";
            };
            case 503 -> "INTERNAL_TOKEN_NOT_CONFIGURED".equals(remoteCode)
                    ? "INTERNAL_TOKEN_NOT_CONFIGURED" : "RULE_SYNC_UNAVAILABLE";
            case 504 -> "RULE_SYNC_TIMEOUT";
            default -> "HTTP_" + status;
        };
        return new RuleClientException(code, status >= 500 || status == 429 || status == 408);
    }
}
