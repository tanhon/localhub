package com.localhub.common.exception;

import lombok.Getter;

/**
 * 项目统一错误码
 */
@Getter
public enum ErrorCode {

    BAD_REQUEST(400, "请求参数错误"),
    UNAUTHORIZED(401, "请先登录"),
    FORBIDDEN(403, "没有操作权限"),
    NOT_FOUND(404, "请求的资源不存在"),
    CONFLICT(409, "数据状态冲突"),
    PAYLOAD_TOO_LARGE(413, "请求内容过大"),
    UNPROCESSABLE_ENTITY(422, "请求内容不符合规则"),
    INTERNAL_SERVER_ERROR(500, "服务器内部错误"),
    SERVICE_UNAVAILABLE(503, "服务暂时不可用，请稍后重试");



    private final int code;
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

}
