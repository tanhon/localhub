package com.localhub.common.exception;

import java.util.Objects;

/**
 * 可预期的业务异常
 *
 * <p>业务层抛出该异常，由全局异常处理器转换为统一 API 响应</p>
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;

    /**
     * 使用错误码的默认提示创建业务异常
     *
     * @param errorCode 统一错误码
     */
    public BusinessException(ErrorCode errorCode) {
        this(errorCode, errorCode.getDefaultMessage());
    }

    /**
     * 使用自定义提示创建业务异常
     *
     * @param errorCode 统一错误码
     * @param message 错误提示
     */
    public BusinessException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode不能为空");
    }

    /**
     * 使用自定义提示和原始异常创建业务异常
     *
     * @param errorCode 统一错误码
     * @param message 错误提示
     * @param cause 原始异常
     */
    public BusinessException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode不能为空");
    }

    /**
     * 获取统一错误码
     *
     * @return 统一错误码
     */
    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
